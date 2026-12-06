package com.ecat.core.Supervisor.Protocol;

/**
 * 解码方向的结构化违规（包内私有）：携带 {@link MalformedKind} 一路抛到 tryParse 收敛为
 * MALFORMED 结果。编码方向不走它——编码侧值域非法保持裸 {@link IllegalArgumentException}
 * （编码错是自家代码 bug，启动即炸；解码错是线上数据常态防御，逐行显式报畸形）。
 */
final class ProtocolViolation extends IllegalArgumentException {

    private final MalformedKind kind;

    ProtocolViolation(MalformedKind kind, String message) {
        super(message);
        this.kind = kind;
    }

    MalformedKind kind() {
        return kind;
    }
}
