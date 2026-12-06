package com.ecat.core.Supervisor.Protocol;

import lombok.Value;

/**
 * 协议行与控制行共用的解析结果（唯一形态）：
 * {@code NOT_PROTOCOL} = 普通日志行交转发（仅协议行通道出现，stdin 控制行无转发语义）；
 * {@code MESSAGE} = 解析成功携带载荷；{@code MALFORMED} = 违反契约，携带结构化
 * {@link MalformedKind} 与人读详情——三态显式，不用 null / 异常表达「不是给我的行」。
 *
 * @param <T> 载荷类型（协议行 = {@link Message}，控制行 = {@link ControlLine}）
 */
@Value
public class ParseResult<T> {

    public enum Kind { NOT_PROTOCOL, MESSAGE, MALFORMED }

    Kind kind;
    T value;
    MalformedKind malformedKind;
    String reason;

    public static <T> ParseResult<T> notProtocol() {
        return new ParseResult<>(Kind.NOT_PROTOCOL, null, null, null);
    }

    public static <T> ParseResult<T> of(T value) {
        return new ParseResult<>(Kind.MESSAGE, value, null, null);
    }

    public static <T> ParseResult<T> malformed(MalformedKind kind, String reason) {
        return new ParseResult<>(Kind.MALFORMED, null, kind, reason);
    }
}
