package com.ecat.core.Supervisor;

import java.util.Objects;

import com.ecat.core.Supervisor.Protocol.ExitReason;

import lombok.Getter;

/**
 * core 退出前的宣告（reason / code / message）。declareExit 首写胜出，进程实际退出码只进日志不参与判定；
 * 宣告仅在 {@link TerminationCause#PROCESS_EXIT} 时被 supervisor 采信（意图优先，README §1.5）。
 * reason 与 code 固定配对，构造期即校验——配对是冻结契约，错配说明上游坏了。
 */
@Getter
public final class ExitDeclaration {

    private final ExitReason reason;
    private final int code;
    private final String message;

    private ExitDeclaration(ExitReason reason, int code, String message) {
        if (reason == null) {
            throw new IllegalArgumentException("reason 不能为 null");
        }
        Objects.requireNonNull(message, "message 不能为 null（空串表示「无附加说明」）——"
                + "null 放进来会把 NPE 拖到 summary() 才炸，掩盖真正的坏调用方");
        if (reason.code() != code) {
            throw new IllegalArgumentException("reason 与 code 不配对: " + reason.name() + "=" + reason.code() + " 但给的是 " + code);
        }
        this.reason = reason;
        this.code = code;
        this.message = message;
    }

    /** 按宣告构造：code 由 reason 契约表直接推导（配对天然成立）。 */
    public static ExitDeclaration of(ExitReason reason, String message) {
        return new ExitDeclaration(reason, reason.code(), message);
    }

    /** 按显式码构造（例如来自解析 EXIT 行的 code 字段），配对不符抛 IllegalArgumentException。 */
    public static ExitDeclaration of(ExitReason reason, int code, String message) {
        return new ExitDeclaration(reason, code, message);
    }
}
