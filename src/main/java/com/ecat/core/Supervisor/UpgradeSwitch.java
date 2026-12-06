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

package com.ecat.core.Supervisor;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Objects;
import java.util.function.Supplier;
import java.util.jar.Attributes;
import java.util.jar.JarFile;
import java.util.jar.Manifest;

import com.ecat.core.Supervisor.Protocol.ControlLine;
import com.ecat.core.Supervisor.Protocol.Message;

/**
 * 升级切换状态机（设计 §4.5 / §6.6）：输入 = 通道收到的 SWITCH 消息 + 当前指针，输出 =
 * 对指针的一次翻转或回退。进程的起停归 {@link SupervisorLoop}——本类只裁决「起哪个 jar、
 * 指针怎么变、切换算成还是败」，每个裁决一行 {@code [supervisor]} 日志（排障唯一现场）。
 *
 * <p>三方版本校验（§4.2）：① core-api 发起前已核「下载坐标版本 == jar manifest 版本」（不在
 * 本侧）；② 本类翻指针前自己开 {@code JarFile} 读 manifest，等于 {@code SWITCH.version} 才继续；
 * ③ 新核 {@code BOOT_OK.jar == targetJar && BOOT_OK.version == SWITCH.version}（由 loop 在验证轮
 * 调 {@link #checkBootOk}）。版本真相源 = fat jar manifest 的 {@code Implementation-Version}。
 *
 * <p>崩溃安全：指针翻转与回退都是「内存改完一次 {@link SupervisorPointer#store()} 原子落盘」，
 * 任一时刻被杀，下一次 supervisor 启动都能据指针（switchState=VERIFYING 即续验，§6.7 续验
 * 状态机）恢复到「起新核验证」或「回退旧核」，不存在既不在新也不在旧的中间态。
 */
public final class UpgradeSwitch {

    /** 崩溃缝退出码（不走 hook，隔离 IT 断言用；与 haltAt=INIT 同码）。 */
    public static final int HALT_EXIT_CODE = 70;

    /** 崩溃缝动作缝：生产 = halt(70)；单测替换成记账断言（测试 JVM 不能真 halt）。 */
    interface HaltAction {
        void halt(String seamName);
    }

    private final SupervisorConfig config;
    private final HaltAction haltAction;

    /** 生产装配：指针走默认路径，缝走真 halt。 */
    public static UpgradeSwitch production(SupervisorConfig config) {
        return new UpgradeSwitch(config, null);
    }

    UpgradeSwitch(SupervisorConfig config, HaltAction haltAction) {
        this.config = Objects.requireNonNull(config, "config");
        this.haltAction = haltAction != null ? haltAction : seam -> Runtime.getRuntime().halt(HALT_EXIT_CODE);
    }

    /** 一个已就绪的切换计划（prepare 通过后的不可变快照，验证轮与收尾共用）。 */
    static final class SwitchPlan {
        final Path targetJar;
        final String version;
        final String planId;
        final int requiredAbi;
        /** 翻指针时的目标摘要：VERIFYING 期间每次起核前复核，封住「校验通过到进程启动之间
         *  目标被同版本异内容替换」的窗口。 */
        final String expectedSha256;

        SwitchPlan(Path targetJar, String version, String planId, int requiredAbi, String expectedSha256) {
            this.targetJar = targetJar;
            this.version = version;
            this.planId = planId;
            this.requiredAbi = requiredAbi;
            this.expectedSha256 = expectedSha256;
        }
    }

    /** prepare 的结果：通过 = plan 非 null；拒绝 = reason 非 null（指针未被改动）。 */
    static final class PrepareResult {
        final SwitchPlan plan;
        final String reason;

        private PrepareResult(SwitchPlan plan, String reason) {
            this.plan = plan;
            this.reason = reason;
        }

        static PrepareResult ok(SwitchPlan plan) {
            return new PrepareResult(plan, null);
        }

        static PrepareResult reject(String reason) {
            return new PrepareResult(null, reason);
        }

        boolean passed() {
            return plan != null;
        }
    }

    // ---- 切换发起：校验 + 翻转（§6.6 前半） ----

    /**
     * 校验 SWITCH 请求并翻转指针。任一校验失败 → 拒绝（指针未动，日志原因由调用方落）；
     * 通过 → 翻转 + switch 四键就位 + 一次原子落盘，随后检查崩溃缝 SWITCH_AFTER_FLIP。
     */
    PrepareResult prepare(Message.Switch request) {
        SupervisorPointer pointer;
        try {
            pointer = SupervisorPointer.load(SupervisorPointer.defaultPath());
        } catch (IllegalStateException corrupt) {
            return PrepareResult.reject("指针读取失败: " + corrupt.getMessage());
        }
        String reject = validateTarget(request);
        if (reject != null) {
            return PrepareResult.reject(reject);
        }
        Path target = normalizeJar(request.getTargetJar());
        SwitchPlan plan = new SwitchPlan(target, request.getVersion(), request.getPlanId(),
                request.getSupervisorAbiRequired(), request.getSha256());
        pointer.flipForSwitch(target.toString(), request.getVersion(),
                request.getSupervisorAbiRequired(), request.getPlanId(), request.getSha256());
        try {
            pointer.store();
        } catch (IOException e) {
            return PrepareResult.reject("指针翻转落盘失败: " + e.getMessage());
        }
        SupervisorLog.info("切换：指针已翻转 current=" + target + " version=" + request.getVersion()
                + " planId=" + request.getPlanId() + "（previous=" + pointer.getPrevious() + "，进入 VERIFYING）");
        if (config.getHaltAt().equals("SWITCH_AFTER_FLIP")) {
            SupervisorLog.error("崩溃缝 haltAt=SWITCH_AFTER_FLIP 生效：halt(" + HALT_EXIT_CODE + ")"
                    + "（指针翻转后、起新核之前，隔离 IT 断言用）");
            haltAction.halt("SWITCH_AFTER_FLIP");
        }
        return PrepareResult.ok(plan);
    }

    /** 校验四连：文件存在非空 → sha256 → manifest 版本 → manifest ABI。返回 null = 全过。 */
    private String validateTarget(Message.Switch request) {
        Path target = normalizeJar(request.getTargetJar());
        if (!Files.isRegularFile(target) || sizeOf(target) <= 0) {
            return "目标 jar 不存在或为空: " + target;
        }
        String actualSha;
        try {
            actualSha = sha256Hex(target);
        } catch (IOException e) {
            return "目标 jar 摘要计算失败: " + target + ": " + e.getMessage();
        }
        if (!actualSha.equalsIgnoreCase(request.getSha256())) {
            return "sha256 不符: 期望=" + request.getSha256() + " 实算=" + actualSha;
        }
        Manifest manifest;
        try (JarFile jarFile = new JarFile(target.toFile())) {
            manifest = jarFile.getManifest();
        } catch (IOException e) {
            return "目标 jar manifest 读取失败: " + target + ": " + e.getMessage();
        }
        if (manifest == null) {
            return "目标 jar 无 manifest: " + target;
        }
        String implVersion = manifest.getMainAttributes().getValue(Attributes.Name.IMPLEMENTATION_VERSION);
        if (!request.getVersion().equals(implVersion)) {
            return "manifest Implementation-Version 与 SWITCH.version 不符: 期望=" + request.getVersion()
                    + " 实际=" + implVersion;
        }
        String abiValue = manifest.getMainAttributes().getValue("Ecat-Supervisor-Abi");
        // ABI 校验期拒绝：目标 jar 要求的 ABI ≤ 运行中 supervisor
        // = 兼容照常切换（低不是拒绝理由，高才在成功后退 75 换代）；缺失或非正整数 = 契约值非法，
        // 在校验期就拒——拖到起核或回退才显形，指针已被翻走，代价高得多
        int manifestAbi;
        if (abiValue == null || abiValue.trim().isEmpty()) {
            return "目标 jar manifest 缺 Ecat-Supervisor-Abi（对运行中 supervisor 的兼容性无从判定）: "
                    + target;
        }
        try {
            manifestAbi = Integer.parseInt(abiValue.trim());
        } catch (NumberFormatException e) {
            return "manifest Ecat-Supervisor-Abi 不是整数: \"" + abiValue + "\"";
        }
        if (manifestAbi <= 0) {
            return "manifest Ecat-Supervisor-Abi 必须是正整数: \"" + abiValue + "\"";
        }
        if (manifestAbi != request.getSupervisorAbiRequired()) {
            return "manifest Ecat-Supervisor-Abi 与 SWITCH.supervisorAbiRequired 不符: 期望="
                    + request.getSupervisorAbiRequired() + " 实际=" + abiValue;
        }
        SupervisorLog.info("切换校验通过: target=" + target + " version=" + request.getVersion()
                + " sha256=" + actualSha + " supervisorAbiRequired=" + request.getSupervisorAbiRequired()
                + " planId=" + request.getPlanId());
        return null;
    }

    // ---- 验证轮（§6.6 三方第 ③ 步） ----

    /**
     * 验证轮的 BOOT_OK 判定：jar 归一化后等于计划目标且版本等于计划版本 → null（通过）；
     * 否则返回失败原因（BOOT_OK 是别的核 / 别的版本——三方校验不过即切换失败）。
     */
    String checkBootOk(SwitchPlan plan, String bootOkJar, String bootOkVersion) {
        Path actual = normalizeJar(bootOkJar);
        if (!actual.equals(plan.targetJar)) {
            return "BOOT_OK.jar 与目标不符: 期望=" + plan.targetJar + " 实际=" + actual;
        }
        if (!plan.version.equals(bootOkVersion)) {
            return "BOOT_OK.version 与目标不符: 期望=" + plan.version + " 实际=" + bootOkVersion;
        }
        return null;
    }

    /**
     * 起核前的目标完整性复核：VERIFYING 期间每次起核（验证轮 + 启动续验）前重算目标
     * jar 的 sha256 与翻指针时记录的期望值比对——sha 校验通过到进程启动之间，目标可被同版本
     * 异内容替换，三方版本校验抓不住这种替换（版本没变）。不符返回失败原因，null = 完整。
     */
    String checkTargetIntact(SwitchPlan plan) {
        if (plan.expectedSha256 == null || plan.expectedSha256.isEmpty()) {
            return "计划缺目标 sha256（指针五键不完整，疑似外部篡改）: " + plan.targetJar;
        }
        if (!Files.isRegularFile(plan.targetJar)) {
            return "目标 jar 不存在: " + plan.targetJar;
        }
        String actualSha;
        try {
            actualSha = sha256Hex(plan.targetJar);
        } catch (IOException e) {
            return "目标 jar 摘要计算失败: " + plan.targetJar + ": " + e.getMessage();
        }
        if (!actualSha.equalsIgnoreCase(plan.expectedSha256)) {
            return "目标 jar 内容与翻指针时不符（同版本异内容替换？）: 期望=" + plan.expectedSha256
                    + " 实算=" + actualSha;
        }
        return null;
    }

    /**
     * 验证成功收尾：只清 {@code switchState} / {@code switchRequiredAbi}，
     * {@code switchTargetVersion} / {@code switchPlanId} 留存为「最近一次成功切换的计划」——
     * 新核事后宣告 UPGRADE_ROLLBACK 时回退告知旧核靠它对账（跨端契约不加字段，靠指针自留底）。
     * 新核要求的 ABI 高于本实现 → 返回 75（loop 据此退出让壳重拉、引导层加载新实现，§4.5
     * 立即生效档）；否则返回 null（继续监管已在跑的新核）。崩溃缝 SWITCH_AFTER_VERIFY 在
     * 清状态之前命中——留下的 VERIFYING 指针正是「验证成功后崩溃」的续验现场（下代
     * supervisor 重做同一验证，方向一致幂等）。
     */
    Integer onVerifySuccess(SwitchPlan plan) {
        SupervisorLog.info("切换验证成功: version=" + plan.version + " planId=" + plan.planId);
        if (config.getHaltAt().equals("SWITCH_AFTER_VERIFY")) {
            SupervisorLog.error("崩溃缝 haltAt=SWITCH_AFTER_VERIFY 生效：halt(" + HALT_EXIT_CODE + ")"
                    + "（验证成功后、清状态 / 退 75 之前，隔离 IT 断言用）");
            haltAction.halt("SWITCH_AFTER_VERIFY");
        }
        SupervisorPointer pointer;
        try {
            pointer = SupervisorPointer.load(SupervisorPointer.defaultPath());
        } catch (IllegalStateException corrupt) {
            // 指针此刻损坏：验证已成功但收尾写不进——如实报错并按成功继续（新核已在跑、指针
            // current 已指向它，最坏情形是下次重启再做一次续验，方向一致）
            SupervisorLog.error("切换验证成功但指针读取失败，收尾未落盘: " + corrupt.getMessage());
            return handoverOrContinue(plan);
        }
        pointer.settleSwitchSuccess();
        try {
            pointer.store();
        } catch (IOException e) {
            SupervisorLog.error("切换验证成功但收尾落盘失败: " + e.getMessage());
        }
        SupervisorLog.info("切换收尾完成（switchState 已清空，计划档案留存，继续监管新核）");
        return handoverOrContinue(plan);
    }

    private Integer handoverOrContinue(SwitchPlan plan) {
        if (plan.requiredAbi > SupervisorMain.SUPERVISOR_ABI) {
            SupervisorLog.error("新核要求 supervisor ABI " + plan.requiredAbi + " > 本实现 "
                    + SupervisorMain.SUPERVISOR_ABI + "，退出 " + SupervisorLoop.P2_SWITCH_HANDOVER_EXIT_CODE
                    + " 交壳重拉（引导层将从新 jar 加载新实现，§4.5 立即生效档）");
            return SupervisorLoop.P2_SWITCH_HANDOVER_EXIT_CODE;
        }
        return null;
    }

    // ---- 回退（§6.6 后半） ----

    /**
     * 回退执行结果（显式三态）：null 语义在「翻回成功」「无目标可退」「落盘失败」
     * 之间无法区分，调用方拿到 null 只能丢掉验证上下文继续跑——指针停在坏目标上的静默重起
     * 正是从这里长出来的。三态各自对应 loop 的明确动作。
     */
    static final class RollbackResult {
        enum Kind {
            /** 已翻回 previous：下一轮从旧核起（可带 CONTEXT 告知）。 */
            ROLLED_BACK,
            /** 无 previous：退到安装件自身（指针 current ← 安装件、清切换态），下一轮从安装件起。 */
            FELL_BACK_TO_INSTALLER,
            /** 落盘失败或安装件不可定位：指针保持原样（可能仍指向坏目标），supervisor 必须退 1。 */
            BLOCKED
        }

        final Kind kind;
        /** 切换失败告知（CONTEXT lastSwitch=FAILED planId=<id>）；无可考计划号为 null（宁缺勿造）。 */
        final ControlLine context;

        private RollbackResult(Kind kind, ControlLine context) {
            this.kind = kind;
            this.context = context;
        }

        static RollbackResult rolledBack(ControlLine context) {
            return new RollbackResult(Kind.ROLLED_BACK, context);
        }

        static RollbackResult fellBackToInstaller(ControlLine context) {
            return new RollbackResult(Kind.FELL_BACK_TO_INSTALLER, context);
        }

        static RollbackResult blocked() {
            return new RollbackResult(Kind.BLOCKED, null);
        }
    }

    /**
     * 切换失败回退：current ← previous、previous 清空、switch 五键清空（一次原子落盘）。
     * 无可回退目标 → 退到安装件自身；落盘失败 → BLOCKED（调用方退 1，绝不在「指针仍指向
     * 坏目标」的状态下静默重起）。
     */
    RollbackResult rollback(SwitchPlan plan, String reason) {
        SupervisorLog.error("切换失败，执行回退: " + reason + "（planId=" + plan.planId + "）");
        return rollbackPointer(plan.planId);
    }

    /**
     * 新核宣告 UPGRADE_ROLLBACK 的回退入口（§5.1 code=23）：planId 取指针。验证成功后
     * {@code switchPlanId} 按收尾语义留存为「最近一次成功切换的计划」，事后回退照样拿得到；
     * 回退完成（{@code flipForRollback}）时五键全清。指针里确实没有（无可考计划）才放弃
     * CONTEXT（宁缺勿造，绝不从宣告 message 猜——跨端契约不加字段）。
     */
    RollbackResult rollbackForDeclaration() {
        SupervisorPointer pointer;
        try {
            pointer = SupervisorPointer.load(SupervisorPointer.defaultPath());
        } catch (IllegalStateException corrupt) {
            SupervisorLog.error("收到 UPGRADE_ROLLBACK 但指针读取失败，无法回退: " + corrupt.getMessage());
            return RollbackResult.blocked();
        }
        SupervisorLog.error("新核自判不可用（UPGRADE_ROLLBACK），执行回退");
        return rollbackPointer(pointer.getSwitchPlanId());
    }

    private RollbackResult rollbackPointer(String planId) {
        SupervisorPointer pointer;
        try {
            pointer = SupervisorPointer.load(SupervisorPointer.defaultPath());
        } catch (IllegalStateException corrupt) {
            SupervisorLog.error("回退落盘前指针读取失败: " + corrupt.getMessage());
            return RollbackResult.blocked();
        }
        if (pointer.canRollback()) {
            Path restored = normalizeJar(pointer.getPrevious());
            pointer.flipForRollback();
            try {
                pointer.store();
            } catch (IOException e) {
                SupervisorLog.error("回退落盘失败（指针仍指向失败目标，拒绝在坏目标上静默重起）: "
                        + e.getMessage());
                return RollbackResult.blocked();
            }
            SupervisorLog.error("已回退: current=" + restored + " version=" + pointer.getCurrentVersion()
                    + "（previous 已清空，档案保留待被告知的旧核 BOOT_OK 后清理）");
            return RollbackResult.rolledBack(failedContext(planId));
        }
        // 无可用 previous（previous 为空，或路径在而文件已不在——切换后 previous 恒非空，
        // 悬空才是现实形态）：退到安装件自身（引导层所在 jar = 引导层认定的安全底座）。
        // 直接改写 current / 版本并清切换态，不经翻回逻辑——翻回会把（可能悬空的）previous
        // 写回 current，等于把指针落在不存在的路径上；也绝不在空 previous 下残留 VERIFYING
        Path installer = installerLocation();
        if (installer == null) {
            SupervisorLog.error("回退不可执行：previous 为空或文件不存在（previous="
                    + pointer.getPrevious() + "），且安装件位置未知（引导层未注入 "
                    + SupervisorPointer.INSTALLER_PROPERTY + "）——拒绝静默重起，按内部错误退出");
            return RollbackResult.blocked();
        }
        Path installerNorm = normalizeJar(installer.toString());
        String installerVersion;
        try {
            installerVersion = implementationVersionOfJar(installerNorm);
        } catch (IllegalStateException brokenInstaller) {
            // 安装件连 manifest 都读不出（目录形态/制品损坏）= 底座本身不可信，写进指针等于把
            // 回退通道一起埋掉——并入阻断路径，留给壳/人工处置
            SupervisorLog.error("安装件不可作为回退底座（manifest 不可读或无版本）: "
                    + brokenInstaller.getMessage() + "——拒绝静默重起，按内部错误退出");
            return RollbackResult.blocked();
        }
        pointer.setCurrent(installerNorm.toString());
        pointer.setCurrentVersion(installerVersion);
        // 悬空的 previous 字符串置空：留着无害，但日后出现同名文件会被误判成可回退目标
        pointer.setPrevious(null);
        pointer.setPreviousVersion(null);
        // 与翻回同形：档案保留（等旧核 BOOT_OK 清），崩溃窗内重启续验可补发告知
        pointer.settleRollbackArchive();
        try {
            pointer.store();
        } catch (IOException e) {
            SupervisorLog.error("退到安装件的回退落盘失败（指针保持原样，拒绝静默重起）: " + e.getMessage());
            return RollbackResult.blocked();
        }
        SupervisorLog.error("已退到安装件自身: current=" + installerNorm + " version=" + installerVersion
                + "（previous 不可用，switch 档案待旧核 BOOT_OK 后清理）");
        return RollbackResult.fellBackToInstaller(failedContext(planId));
    }

    /**
     * 回退告知已被将起的核收下（该轮 BOOT_OK）后清理切换档案：告知写入 stdin 与核真正读到
     * 之间 supervisor 可能崩溃，档案在 BOOT_OK 前保留，重启续验凭它再补发一次 FAILED（重复
     * 告知无害）；核确认活着的第一个 BOOT_OK 才清——提前清掉，旧核计划悬挂无从对账。
     * 只在「发过告知」的流程被调用（loop 以标记保证），不碰成功切换后留作对账的档案。
     */
    void clearSwitchArchiveAfterNotice() {
        SupervisorPointer pointer;
        try {
            pointer = SupervisorPointer.load(SupervisorPointer.defaultPath());
        } catch (IllegalStateException corrupt) {
            SupervisorLog.error("切换档案清理读指针失败: " + corrupt.getMessage());
            return;
        }
        pointer.clearSwitch();
        try {
            pointer.store();
            SupervisorLog.info("回退告知已被新核收下（BOOT_OK），切换档案与验证态已清");
        } catch (IOException e) {
            // 本进程内该清理不重试（标记已消费）；自愈路径 = 下次 supervisor 重启的续验判定
            // 重新补发告知并再次走到这里
            SupervisorLog.error("切换档案清理落盘失败（本进程不再重试，待下次重启续验自愈）: "
                    + e.getMessage());
        }
    }

    /** 回退落盘失败的重试次数（首次尝试之外）；退避三档全用满，默认值单源在 SupervisorConfig。 */
    static final int ROLLBACK_RETRY_LIMIT = 3;
    private static final long[] ROLLBACK_RETRY_BACKOFF_MS = SupervisorConfig.defaultRollbackRetryBackoffMs();

    /** 重试退避的节拍缝（生产 = Thread::sleep；测试注入虚拟钟/记录器）。 */
    interface RetrySleep {
        void sleep(long millis) throws InterruptedException;
    }

    /**
     * 回退落盘失败的重试执行体（loop 与装配期共用）：首次尝试 + 最多 {@link #ROLLBACK_RETRY_LIMIT}
     * 次重试，退避用满 1s/5s/15s 三档，给瞬态故障（目录暂不可写等）恢复窗。耗尽仍 BLOCKED 时打
     * {@code ROLLBACK_BLOCKED} 日志行（写明运维动作）并原样返回 BLOCKED——退出码归调用方
     * （统一退 0 等人工：NSSM 无启动限流，退 1 是约 1.6s 一次的无限重拉）。
     */
    RollbackResult rollbackWithRetry(String reason, Supplier<RollbackResult> attempt,
            RetrySleep sleep, long[] backoffMs) throws InterruptedException {
        RollbackResult result = attempt.get();
        for (int retryNo = 1; result.kind == RollbackResult.Kind.BLOCKED && retryNo <= ROLLBACK_RETRY_LIMIT;
                retryNo++) {
            SupervisorLog.error("回退落盘失败（重试 " + retryNo + "/" + ROLLBACK_RETRY_LIMIT
                    + " 次），按退避重试: " + reason);
            sleep.sleep(backoffMs[retryNo - 1]);
            result = attempt.get();
        }
        if (result.kind == RollbackResult.Kind.BLOCKED) {
            SupervisorLog.error("ROLLBACK_BLOCKED 回退首次加 " + ROLLBACK_RETRY_LIMIT + " 次重试均无法落盘，"
                    + "指针可能仍指向失败目标，supervisor 退 0 等人工：请检查指针目录权限/磁盘空间，"
                    + "人工修复或改写指针前不要重启 supervisor（阻断原因: " + reason + "）");
        }
        return result;
    }

    /** CONTEXT 告知组装：planId 缺失返回 null（契约要求非空，宁缺勿造）。 */
    private static ControlLine failedContext(String planId) {
        if (planId == null || planId.isEmpty()) {
            return null;
        }
        return ControlLine.context("FAILED", planId);
    }

    /** 安装件位置：引导层注入的系统属性（空白视为未注入）。 */
    private static Path installerLocation() {
        String configured = System.getProperty(SupervisorPointer.INSTALLER_PROPERTY);
        if (configured == null || configured.trim().isEmpty()) {
            return null;
        }
        return Paths.get(configured.trim());
    }

    /**
     * 安装件 manifest 版本只读（退底座时给 currentVersion 记账）：jar 读不出 Implementation-Version
     * = 制品损坏，显式失败——把坏底座写进指针等于把回退通道一起埋掉。
     */
    private static String implementationVersionOfJar(Path jar) {
        Manifest manifest;
        try (JarFile jarFile = new JarFile(jar.toFile())) {
            manifest = jarFile.getManifest();
        } catch (IOException e) {
            throw new IllegalStateException("安装件 manifest 不可读（无法作为回退底座记账）: " + jar
                    + ": " + e.getMessage(), e);
        }
        String version = manifest == null ? null
                : manifest.getMainAttributes().getValue(Attributes.Name.IMPLEMENTATION_VERSION);
        if (version == null || version.isEmpty()) {
            throw new IllegalStateException("安装件 manifest 缺 Implementation-Version"
                    + "（无法作为回退底座记账）: " + jar);
        }
        return version;
    }

    /**
     * 启动续验判定（§6.7 崩溃安全）：指针 switchState=VERIFYING → 上代 supervisor 在切换验证
     * 中途退出。先核对「运行中的实现就是指针 current 所指」（supervisor 实现由引导层从指针
     * current 加载；二者不等 = 目标在位但它的 supervisor 实现加载不了，引导层已退回安装件
     * 实现——这个目标没经过本代任何校验，先做完整性复核留证，按验证失败走回退，绝不把它
     * 当普通轮拉起）。相等再按版本差分走向：
     * ① 当前实现 manifest 版本 = 留存目标版本 → 正常验证轮（重做三方校验，方向一致幂等）；
     * ② 版本不等 = 目标已被翻回（引导层快速失败安全网只翻 current/previous、留下档案）→
     *    给将要起的核补发 {@code CONTEXT lastSwitch=FAILED planId=<留存计划号>}；档案等旧核
     *    BOOT_OK 后才清（告知已写入而核未读到时 supervisor 崩溃，重启会再补发一次，重复无害）。
     * NONE = 无续验（指针不在验证态或读不出来）。
     */
    ResumeDecision resumeDecision(Path selfImplementation) throws InterruptedException {
        return resumeDecision(selfImplementation, millis -> { }, ROLLBACK_RETRY_BACKOFF_MS);
    }

    ResumeDecision resumeDecision(Path selfImplementation, RetrySleep retrySleep, long[] retryBackoffMs)
            throws InterruptedException {
        SupervisorPointer pointer;
        try {
            pointer = SupervisorPointer.load(SupervisorPointer.defaultPath());
        } catch (IllegalStateException corrupt) {
            SupervisorLog.error("启动读指针失败，无续验: " + corrupt.getMessage());
            return ResumeDecision.none();
        }
        if (!pointer.isVerifying()) {
            return ResumeDecision.none();
        }
        SwitchPlan plan = new SwitchPlan(normalizeJar(pointer.getCurrent()), pointer.getSwitchTargetVersion(),
                pointer.getSwitchPlanId(), pointer.getSwitchRequiredAbi(), pointer.getSwitchTargetSha256());
        Path selfNorm = normalizeJar(selfImplementation.toString());
        Path pointerCurrent = normalizeJar(pointer.getCurrent());
        if (!pointerCurrent.equals(selfNorm)) {
            String intact = checkTargetIntact(plan);
            SupervisorLog.error("启动续验：运行中实现(" + selfNorm + ")不是指针 current 所指("
                    + pointerCurrent + ")——目标未经本代校验，按验证失败回退（完整性复核: "
                    + (intact == null ? "一致" : intact) + "，planId=" + plan.planId + "）");
            String reason = "启动续验：目标在位但其 supervisor 实现不可加载";
            RollbackResult rollback = rollbackWithRetry(reason, () -> rollback(plan, reason),
                    retrySleep, retryBackoffMs);
            if (rollback.kind == RollbackResult.Kind.BLOCKED) {
                return ResumeDecision.blocked();
            }
            return ResumeDecision.verificationFailed(rollback.context);
        }
        String selfVersion = implementationVersionOfJar(selfImplementation);
        if (!pointer.getSwitchTargetVersion().equals(selfVersion)) {
            SupervisorLog.error("启动续验：当前实现版本(" + selfVersion + ")≠留存目标版本("
                    + pointer.getSwitchTargetVersion() + ")——目标已被翻回，给将起的核补发切换失败告知"
                    + "（planId=" + plan.planId + "，档案待旧核 BOOT_OK 后清理）");
            return ResumeDecision.targetRolledBack(failedContext(plan.planId));
        }
        SupervisorLog.info("启动续验：指针 switchState=VERIFYING，第一轮按验证轮执行（target="
                + plan.targetJar + " version=" + plan.version + " planId=" + plan.planId + "）");
        return ResumeDecision.verify(plan);
    }

    /** 启动续验判定结果：NONE / 重做验证轮 / 目标已被翻回（带补发告知）/ 目标不可信已回退 / 回退被阻断。 */
    static final class ResumeDecision {
        enum Kind { NONE, VERIFY, TARGET_ROLLED_BACK, VERIFICATION_FAILED, BLOCKED }

        final Kind kind;
        final SwitchPlan plan;
        final ControlLine rollbackNotice;

        private ResumeDecision(Kind kind, SwitchPlan plan, ControlLine rollbackNotice) {
            this.kind = kind;
            this.plan = plan;
            this.rollbackNotice = rollbackNotice;
        }

        static ResumeDecision none() {
            return new ResumeDecision(Kind.NONE, null, null);
        }

        static ResumeDecision verify(SwitchPlan plan) {
            return new ResumeDecision(Kind.VERIFY, plan, null);
        }

        static ResumeDecision targetRolledBack(ControlLine notice) {
            return new ResumeDecision(Kind.TARGET_ROLLED_BACK, null, notice);
        }

        static ResumeDecision verificationFailed(ControlLine notice) {
            return new ResumeDecision(Kind.VERIFICATION_FAILED, null, notice);
        }

        static ResumeDecision blocked() {
            return new ResumeDecision(Kind.BLOCKED, null, null);
        }
    }

    // ---- 工具 ----

    /** jar 路径归一化：绝对化 + 规范化 + 符号链接解析（文件在时；不存在保留规范化路径）。 */
    static Path normalizeJar(String path) {
        Path normalized = Paths.get(path).toAbsolutePath().normalize();
        try {
            return normalized.toRealPath();
        } catch (IOException | SecurityException e) {
            return normalized;
        }
    }

    private static long sizeOf(Path file) {
        try {
            return Files.size(file);
        } catch (IOException e) {
            return -1L;
        }
    }

    static String sha256Hex(Path file) throws IOException {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IOException("JVM 缺 SHA-256 算法（不可能的平台缺失）", e);
        }
        try (InputStream in = Files.newInputStream(file, StandardOpenOption.READ)) {
            byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) > 0) {
                digest.update(buffer, 0, read);
            }
        }
        StringBuilder hex = new StringBuilder(digest.getDigestLength() * 2);
        for (byte b : digest.digest()) {
            hex.append(Character.forDigit((b >> 4) & 0xF, 16)).append(Character.forDigit(b & 0xF, 16));
        }
        return hex.toString();
    }
}
