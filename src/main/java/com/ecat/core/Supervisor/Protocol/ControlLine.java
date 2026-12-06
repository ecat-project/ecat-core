package com.ecat.core.Supervisor.Protocol;

import java.util.Map;
import java.util.Objects;

/**
 * 控制行（supervisor→core 的 stdin，契约冻结）：{@code STOP} 请求优雅退出；
 * P2 预留 {@code CONTEXT lastSwitch=FAILED planId=<id>}（回退结果告知，旧核作废计划）。
 *
 * <p>与协议行的区别：stdin 是专用通道，没有「转发」语义，控制行不带 {@code \u0001} 前缀，
 * 无法识别的行一律 MALFORMED。值转义与 token / 字段解析与 {@link ProtocolCodec} 同源
 * （{@link LineFormat}）——转义与解析规则只有一个真相源。
 */
public final class ControlLine {

    private final Kind kind;
    private final String lastSwitch;
    private final String planId;

    private ControlLine(Kind kind, String lastSwitch, String planId) {
        this.kind = kind;
        this.lastSwitch = lastSwitch;
        this.planId = planId;
    }

    public Kind getKind() {
        return kind;
    }

    public String getLastSwitch() {
        return lastSwitch;
    }

    public String getPlanId() {
        return planId;
    }

    /** 优雅停机请求：core 的 stdin 读线程收到后走 shutdown hook 路径退出（绝不 destroy，README §1.6）。 */
    public static ControlLine stop() {
        return new ControlLine(Kind.STOP, null, null);
    }

    /** P2：supervisor 起旧核时告知「上次切换失败」，旧核作废升级计划。本期只做编码与解析。 */
    public static ControlLine context(String lastSwitch, String planId) {
        return new ControlLine(Kind.CONTEXT, lastSwitch, planId);
    }

    /** 编码为 stdin 行（不含换行）。值经与协议行同表的转义。 */
    public String encode() {
        if (kind == Kind.STOP) {
            return "STOP";
        }
        return "CONTEXT lastSwitch=" + ProtocolCodec.escape(lastSwitch)
                + " planId=" + ProtocolCodec.escape(planId);
    }

    /**
     * 解析一行：{@code STOP} / {@code CONTEXT …} → MESSAGE（载荷经 {@link #getKind()} 区分）；
     * 其余一律 MALFORMED（携带结构化 kind 与原因）。必填键缺失 / 空串、重复键、坏转义均报畸形；
     * 未知多余键忽略（加法演进）。返回类型与协议行共用 {@link ParseResult}（NOT_PROTOCOL 形态本通道不产生）。
     */
    public static ParseResult<ControlLine> tryParse(String line) {
        Objects.requireNonNull(line, "line");
        try {
            if ("STOP".equals(line)) {
                return ParseResult.of(stop());
            }
            if (line.isEmpty() || !line.startsWith("CONTEXT ")) {
                throw new ProtocolViolation(MalformedKind.UNKNOWN_MESSAGE, "无法识别的控制行: " + line);
            }
            Map<String, String> fields = LineFormat.parseFields(
                    LineFormat.splitTokens(line.substring("CONTEXT ".length())));
            return ParseResult.of(context(required(fields, "lastSwitch"), required(fields, "planId")));
        } catch (ProtocolViolation v) {
            return ParseResult.malformed(v.kind(), v.getMessage());
        }
    }

    /** lastSwitch / planId 都是身份键：缺失或空串都报畸形（与协议行身份键同规）。 */
    private static String required(Map<String, String> fields, String key) {
        String value = fields.get(key);
        if (value == null) {
            throw new ProtocolViolation(MalformedKind.MISSING_KEY, "缺少必填键: " + key);
        }
        if (value.isEmpty()) {
            throw new ProtocolViolation(MalformedKind.EMPTY_VALUE, "身份键 " + key + " 值为空串");
        }
        return value;
    }

    public enum Kind { STOP, CONTEXT }
}
