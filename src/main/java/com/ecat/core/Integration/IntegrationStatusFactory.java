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

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;

/**
 * 操作结果 → {@link IntegrationStatus} 的唯一成形点（门面与生命周期管线的 builder
 * 内联成形已全部收编于此）：纯静态函数、无 I/O、无状态、不抛。两份职责——
 * <ol>
 * <li>{@link LifecycleOutcome}（或三个命名方法的「复制当前能力位再清一位」形态）到
 * 对外状态的字段映射，能力位与消息文案集中在此逐字照搬，分支×状态的展开有唯一归属；</li>
 * <li>失败原因文本族（根因链、消息封顶、整账封顶），装载的 boot catch、启动对账与
 * 生命周期操作的失败回执共用——文本是登记文件与状态接口的对外契约，格式改动即行为改动。</li>
 * </ol>
 */
final class IntegrationStatusFactory {

    private IntegrationStatusFactory() {
    }

    // ==================== 操作结果映射 ====================

    /**
     * 生命周期操作通用返回点成形：只对 outcome 里非 null 的字段调 builder setter，
     * 未设字段沿用 {@link IntegrationStatus.Builder} 默认值（空列表 / lastUpdate=构建时刻 /
     * enabled=false）。锁定位随状态推导：现行 31 个返回点的 locked 恒等于
     * {@code state.isPending()}（锁定拒绝的当前态必为 PENDING_*，受理态必落 PENDING_*，
     * 拒绝/成功态必为非 PENDING），故 outcome 不设 locked 字段。
     */
    static IntegrationStatus of(String coordinate, LifecycleOutcome outcome) {
        IntegrationStatus.Builder builder = IntegrationStatus.builder().coordinate(coordinate);
        if (outcome.getState() != null) {
            builder.state(outcome.getState())
                    .isLocked(outcome.getState().isPending());
        }
        if (outcome.getMessage() != null) {
            builder.message(outcome.getMessage());
        }
        if (outcome.getCapability() != null) {
            LifecycleOutcome.Capability capability = outcome.getCapability();
            caps(builder, capability.canEnable(), capability.canDisable(),
                    capability.canRemove(), capability.canUpgrade());
        }
        if (outcome.getDependencies() != null) {
            builder.dependencies(outcome.getDependencies());
        }
        if (outcome.getDependents() != null) {
            builder.dependents(outcome.getDependents());
        }
        if (outcome.getVersion() != null) {
            builder.version(outcome.getVersion());
        }
        if (outcome.getPendingVersion() != null) {
            builder.pendingVersion(outcome.getPendingVersion());
        }
        return builder.build();
    }

    /** 集成不是停止状态，无法启用（enable 非停止态返回点）。 */
    private static final String MSG_ENABLE_NOT_STOPPED = "集成不是停止状态，无法启用";

    /** 集成不是运行状态，无法停用（disable 非运行态返回点）。 */
    private static final String MSG_DISABLE_NOT_RUNNING = "集成不是运行状态，无法停用";

    /** 新版本 JAR 文件不存在: <jarPath>（upgrade 新 jar 缺返回点）。 */
    private static final String MSG_UPGRADE_JAR_MISSING = "新版本 JAR 文件不存在: ";

    /**
     * enable 非停止态拒绝（复制当前能力位、再清 canEnable）：只有 3 处这种「复制再清一位」
     * 的返回点、形状各异，抽象成「清哪一位」的参数反而是布尔位换皮，故显式命名而非进
     * {@link LifecycleOutcome.Capability} 枚举。
     */
    static IntegrationStatus enableNotStopped(String coordinate, IntegrationStatus current) {
        return IntegrationStatus.builder()
                .coordinate(coordinate)
                .state(current.getState())
                .message(MSG_ENABLE_NOT_STOPPED)
                .isLocked(false)
                .canEnable(false)
                .canDisable(current.canDisable())
                .canRemove(current.canRemove())
                .canUpgrade(current.canUpgrade())
                .build();
    }

    /** disable 非运行态拒绝（复制当前能力位、再清 canDisable）。 */
    static IntegrationStatus disableNotRunning(String coordinate, IntegrationStatus current) {
        return IntegrationStatus.builder()
                .coordinate(coordinate)
                .state(current.getState())
                .message(MSG_DISABLE_NOT_RUNNING)
                .isLocked(false)
                .canEnable(current.canEnable())
                .canDisable(false)
                .canRemove(current.canRemove())
                .canUpgrade(current.canUpgrade())
                .build();
    }

    /** upgrade 新 jar 缺（复制当前能力位、再清 canUpgrade），带旧版本号。 */
    static IntegrationStatus upgradeJarMissing(String coordinate, IntegrationStatus current,
            String currentVersion, String newJarPath) {
        return IntegrationStatus.builder()
                .coordinate(coordinate)
                .state(current.getState())
                .message(MSG_UPGRADE_JAR_MISSING + newJarPath)
                .version(currentVersion)
                .isLocked(false)
                .canEnable(current.canEnable())
                .canDisable(current.canDisable())
                .canRemove(current.canRemove())
                .canUpgrade(false)
                .build();
    }

    /** 四格能力位一次写入（枚举映射与三个命名方法共用）。 */
    private static IntegrationStatus.Builder caps(IntegrationStatus.Builder builder,
            boolean canEnable, boolean canDisable, boolean canRemove, boolean canUpgrade) {
        return builder
                .canEnable(canEnable)
                .canDisable(canDisable)
                .canRemove(canRemove)
                .canUpgrade(canUpgrade);
    }

    // ==================== 失败原因文本族（自 IntegrationLoader 归位，原样） ====================

    /**
     * 失败原因文本拼接根因链：登记文件与状态接口面向人读，最常见的 onStart 失败（库连不上、
     * 端口占用、设备不可达）根因只在 cause 链里，只取最外层消息时读者看到的是
     * 「onStart 失败: <坐标>」，排障仍须翻日志——把各层根因按「外层在前、根因在后」
     * 接在既有前缀形态之后（前缀语义不变，对既有读 failureReason 的调用方零影响）。
     * 消息为空的层（典型 NullPointerException）过去整层跳过，链里的 NPE 在账上彻底消失——现在写
     * 「类名: (无消息) at 抛出点」，不拼「: null」尾巴。抛出点只给空消息层：一处约 90 字
     * （全限定类名+文件），每层都带会把最深层根因挤出整账 500 字封顶，而有消息的层消息本身就是定位信息。
     *
     * <p>防御边界（坏异常不得拖死启动）：cause 链从 failure 的 cause 起最多向下 8 层；
     * IdentityHashMap 防环（cause 链理论无环，但不受信实现可能自环）。只走异常对象，不解析日志文本。
     */
    private static final int ROOT_CAUSE_MAX_DEPTH = 8;
    private static final String ROOT_CAUSE_SEPARATOR = " ← ";

    static String appendRootCauseChain(String baseReason, Throwable failure) {
        StringBuilder text = new StringBuilder(baseReason);
        Set<Throwable> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        visited.add(failure);
        int depth = 0;
        Throwable layer = failure.getCause();
        while (layer != null && !visited.contains(layer) && depth < ROOT_CAUSE_MAX_DEPTH) {
            visited.add(layer);
            String message = layer.getMessage();
            text.append(ROOT_CAUSE_SEPARATOR)
                    .append(layer.getClass().getSimpleName())
                    .append(": ")
                    .append(message != null && !message.trim().isEmpty()
                            ? message
                            : "(无消息) at " + throwOrigin(layer));
            layer = layer.getCause();
            depth++;
        }
        return text.toString();
    }

    /**
     * 失败账里「异常自身」的描述，形态 {@code exception=<类名>, reason=<消息>}（有消息时与既有格式
     * 逐字一致）。消息字段见 {@link #describeReason}。
     */
    static String describeException(Throwable failure) {
        return "exception=" + failure.getClass().getName() + ", reason=" + describeReason(failure);
    }

    /**
     * 失败账里的消息字段，开机装载与启用重试两条路径共用：有消息原样；消息为空（null 或全空白）
     * 写 {@code (无消息), at <抛出点>}——典型是 NullPointerException（Java 8 无 helpful message），
     * 只写 reason=null 读账的人无从下手（依赖宿主缺席的集成账面只剩一个 NPE）；
     * 抛出点取异常自身栈顶帧（哪个类哪一行抛的），是登记文件里唯一能定位到代码的信息。
     *
     * <p>消息先封顶 {@value #EXCEPTION_MESSAGE_MAX_LENGTH}：整账封顶施于最终文本，HTTP 库把整页
     * 响应塞进 message 时其后的根因链会被整账封顶截掉——根因恰恰比消息开头值钱。
     */
    private static final int EXCEPTION_MESSAGE_MAX_LENGTH = 300;

    static String describeReason(Throwable failure) {
        String message = failure.getMessage();
        if (message == null || message.trim().isEmpty()) {
            return "(无消息), at " + throwOrigin(failure);
        }
        return message.length() > EXCEPTION_MESSAGE_MAX_LENGTH
                ? capText(message, EXCEPTION_MESSAGE_MAX_LENGTH)
                : message;
    }

    /**
     * 异常自身栈顶帧 = 抛出点；无栈时写 unknown，不省略字段（账的格式稳定，读账方按字段取）。
     * 动态生成类（代理等）的帧没有源文件名，写「未知源文件」而不是拼出 {@code (null:-1)}。
     */
    private static String throwOrigin(Throwable failure) {
        StackTraceElement[] stack = failure.getStackTrace();
        if (stack.length == 0) {
            return "unknown";
        }
        StackTraceElement top = stack[0];
        String source = top.getFileName() != null
                ? top.getFileName() + ":" + top.getLineNumber()
                : "未知源文件";
        return top.getClassName() + "." + top.getMethodName() + "(" + source + ")";
    }

    /**
     * 登记原因整体封顶：超长异常消息不得撑爆登记文件与状态接口文本。封顶施于
     * <b>最终文本</b>（各装配点出口），不施于中间明细——对账处还会拼 {@code type=<级>; }
     * 前缀，若在明细层先封顶，前缀会把最终文本顶破上限（实测 500+11=511）。
     * 超出 {@value #FAILURE_REASON_MAX_LENGTH} 字符截断并标注已截断。
     */
    private static final int FAILURE_REASON_MAX_LENGTH = 500;
    private static final String FAILURE_REASON_TRUNCATION_MARKER = "…(已截断)";

    static String capFailureReason(String reason) {
        return capText(reason, FAILURE_REASON_MAX_LENGTH);
    }

    /** 按上限截断并带截断标记，不足上限原样返回；异常消息封顶与整账封顶共用同一切法。 */
    private static String capText(String text, int maxLength) {
        if (text.length() <= maxLength) {
            return text;
        }
        int cut = maxLength - FAILURE_REASON_TRUNCATION_MARKER.length();
        // 截断按 UTF-16 单元切，切点可能落在增补平面字符（emoji、CJK 扩展 B）的代理对中间：
        // 保留段末字符是高代理项时回退一个单元保住完整字符——孤立代理项是非法 UTF-16，
        // SnakeYAML 写登记文件即抛 YAMLException 并逃出 loadIntegrations/enableIntegration，
        // 坏异常不得拖死启动。上限远大于标注长度，回退一个单元不会把结果退成空串。
        if (Character.isHighSurrogate(text.charAt(cut - 1))) {
            cut--;
        }
        return text.substring(0, cut) + FAILURE_REASON_TRUNCATION_MARKER;
    }
}
