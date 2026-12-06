package com.ecat.core.Supervisor.Protocol;

/**
 * 畸形行的结构化分类：上层日志与处置按 kind 分流（例如 UNKNOWN_REASON 提示协议演进窗口、
 * DUPLICATE_KEY 指向上游写坏、TOO_LONG 指向超长宣告），不靠解析自由文本——
 * 「core 未宣告」与「core 宣告过但无法解析」两种可观测情形据此区分。
 * 与 {@link ParseResult#getReason()}（人读详情）并存：kind 供程序判断，reason 供日志。
 */
public enum MalformedKind {
    /** 未知消息名 / 空消息名 / 控制行无法识别。 */
    UNKNOWN_MESSAGE,
    /** EXIT 的 reason 名不在冻结契约表内。 */
    UNKNOWN_REASON,
    /** 必填键缺失。 */
    MISSING_KEY,
    /** 身份键值为空串——空串让事件无法定位到具体 run / 对象，与缺键同罪。 */
    EMPTY_VALUE,
    /** 值类型或值域不符：非整数、负数、超 int 范围、code 越界、sha256 格式错。 */
    BAD_TYPE,
    /** EXIT 的 reason 与 code 不配对。 */
    REASON_CODE_MISMATCH,
    /** 同一键出现两次。 */
    DUPLICATE_KEY,
    /** 未知转义或结尾悬空反斜杠。 */
    BAD_ESCAPE,
    /** 值超长（EXIT message ≤ 1024 字符，README §3）。 */
    TOO_LONG,
    /** token 不含 '=' / 键为空 / 多余空格切出空 token。 */
    BAD_TOKEN
}
