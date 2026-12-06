package com.ecat.core.Supervisor.Protocol;

import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 协议行编解码（唯一真相源：core 端编码、supervisor 端解码共用）。
 *
 * <p>线格式：行首 {@code \u0001}，接消息名（RUN / HB / BOOT_OK / EXIT / SWITCH），
 * 接若干 {@code key=value}（单空格分隔，切分与字段解析统一走 {@link LineFormat}）；值内
 * {@code \}→{@code \\}、空格→{@code \s}、换行→{@code \n}、回车→{@code \r}、制表→{@code \t}，保证一行一条。
 * stdout 是 core 的日志主通道（logback 控制台 appender 等），协议行靠「行首控制字符」与其区分，
 * 其余行原样转发（README §1.3）。
 *
 * <p>演进规则：未知消息名 / 键属加法演进窗口——未知多余键忽略；未知消息名报 MALFORMED 由上层按安全默认处置。
 * 本类零依赖（只 java.*）、零日志：畸形原因以结构化 {@link MalformedKind} 显式携带，交给有日志的层处置。
 */
public final class ProtocolCodec {

    private ProtocolCodec() {
    }

    /**
     * 编码一条协议行（不含换行，调用方自行与 {@code \n} 拼接，写法固定 {@code "\n\u0001…\n"} 保证行首）。
     * 值域非法（pid/ts/bootMs 负、code 与 reason 不配对、sha256 非 64 位小写十六进制、
     * supervisorAbiRequired &lt; 1、EXIT message 超 1024 字符）抛 {@link IllegalArgumentException}
     * ——编码方向与解码方向共用同一套把关。
     */
    public static String encode(Message message) {
        if (message instanceof Message.Run) {
            Message.Run m = (Message.Run) message;
            require(m.getPid() >= 0, "pid 必须 ≥ 0");
            return SOH + "RUN runId=" + escape(m.getRunId()) + " pid=" + m.getPid()
                    + " jar=" + escape(m.getJar()) + " version=" + escape(m.getVersion());
        }
        if (message instanceof Message.Heartbeat) {
            Message.Heartbeat m = (Message.Heartbeat) message;
            require(m.getTs() >= 0, "ts 必须 ≥ 0");
            return SOH + "HB ts=" + m.getTs();
        }
        if (message instanceof Message.BootOk) {
            Message.BootOk m = (Message.BootOk) message;
            require(m.getBootMs() >= 0, "bootMs 必须 ≥ 0");
            return SOH + "BOOT_OK runId=" + escape(m.getRunId()) + " jar=" + escape(m.getJar())
                    + " version=" + escape(m.getVersion()) + " bootMs=" + m.getBootMs();
        }
        if (message instanceof Message.Exit) {
            Message.Exit m = (Message.Exit) message;
            require(m.getReason().code() == m.getCode(),
                    "reason 与 code 不配对: " + m.getReason().name() + "=" + m.getReason().code()
                            + " 但给的是 " + m.getCode());
            require(m.getMessage().length() <= MAX_MESSAGE_CHARS, "EXIT message 超 1024 字符: " + m.getMessage().length());
            return SOH + "EXIT reason=" + escape(m.getReason().name()) + " code=" + m.getCode()
                    + " message=" + escape(m.getMessage());
        }
        if (message instanceof Message.Switch) {
            Message.Switch m = (Message.Switch) message;
            require(isSha256(m.getSha256()), "sha256 必须是 64 位小写十六进制");
            require(m.getSupervisorAbiRequired() >= 1, "supervisorAbiRequired 必须 ≥ 1");
            return SOH + "SWITCH targetJar=" + escape(m.getTargetJar()) + " sha256=" + m.getSha256()
                    + " version=" + escape(m.getVersion()) + " planId=" + escape(m.getPlanId())
                    + " supervisorAbiRequired=" + m.getSupervisorAbiRequired();
        }
        throw new IllegalArgumentException("未知消息类型: " + message.getClass().getName());
    }

    /**
     * 解析一行：行首不是 {@code \u0001} → NOT_PROTOCOL（普通日志行，交转发）；
     * 协议行 → MESSAGE（携带消息对象）；协议行但违反契约 → MALFORMED（携带结构化 kind 与原因）。
     * 身份键（runId/pid/ts/jar/version/bootMs/reason/code/targetJar/sha256/planId/supervisorAbiRequired）
     * 缺失或空串均 MALFORMED；EXIT 的 message 空串或缺省仍合法（上限 1024 字符）。
     */
    public static ParseResult<Message> tryParse(String line) {
        Objects.requireNonNull(line, "line");
        if (line.isEmpty() || line.charAt(0) != SOH) {
            return ParseResult.notProtocol();
        }
        try {
            String body = line.substring(1);
            if (body.isEmpty()) {
                throw new ProtocolViolation(MalformedKind.UNKNOWN_MESSAGE, "空消息名");
            }
            List<String> tokens = LineFormat.splitTokens(body);
            String name = tokens.get(0);
            Map<String, String> fields = LineFormat.parseFields(tokens.subList(1, tokens.size()));
            // 未知多余键在下方取值时天然忽略——加法演进（只增不改）
            if ("RUN".equals(name)) {
                return ParseResult.of(new Message.Run(
                        required(fields, "runId"), requiredNonNegativeLong(fields, "pid"),
                        required(fields, "jar"), required(fields, "version")));
            }
            if ("HB".equals(name)) {
                return ParseResult.of(new Message.Heartbeat(requiredNonNegativeLong(fields, "ts")));
            }
            if ("BOOT_OK".equals(name)) {
                return ParseResult.of(new Message.BootOk(
                        required(fields, "runId"), required(fields, "jar"),
                        required(fields, "version"), requiredNonNegativeLong(fields, "bootMs")));
            }
            if ("EXIT".equals(name)) {
                return ParseResult.of(parseExit(fields));
            }
            if ("SWITCH".equals(name)) {
                return ParseResult.of(parseSwitch(fields));
            }
            throw new ProtocolViolation(MalformedKind.UNKNOWN_MESSAGE, "未知消息名: " + name);
        } catch (ProtocolViolation v) {
            // 缺键 / 空值 / 类型值域 / reason 名未知 / 不配对 / 超长——全部按契约显式报畸形，不猜测兜底
            return ParseResult.malformed(v.kind(), v.getMessage());
        }
    }

    /** EXIT：message 缺省即空串（「无附加说明」是合法宣告）；上限 1024 字符两向把关。 */
    private static Message.Exit parseExit(Map<String, String> fields) {
        ExitReason reason;
        try {
            reason = ExitReason.byName(required(fields, "reason"));
        } catch (IllegalArgumentException e) {
            throw new ProtocolViolation(MalformedKind.UNKNOWN_REASON, e.getMessage());
        }
        long code = requiredLong(fields, "code");
        require(code >= 0 && code <= 255, MalformedKind.BAD_TYPE, "code 必须在 0–255");
        if (reason.code() != (int) code) {
            throw new ProtocolViolation(MalformedKind.REASON_CODE_MISMATCH,
                    "reason 与 code 不配对: " + reason.name() + "=" + reason.code() + " 但给的是 " + code);
        }
        String message = fields.containsKey("message") ? fields.get("message") : "";
        require(message.length() <= MAX_MESSAGE_CHARS, MalformedKind.TOO_LONG,
                "EXIT message 超 1024 字符: " + message.length());
        return new Message.Exit(reason, (int) code, message);
    }

    /** SWITCH：supervisorAbiRequired 按 int 严格解析——(int) 截断会把 2^32+1 伪装成合法小值。 */
    private static Message.Switch parseSwitch(Map<String, String> fields) {
        String sha256 = required(fields, "sha256");
        require(isSha256(sha256), MalformedKind.BAD_TYPE, "sha256 必须是 64 位小写十六进制");
        String abiRaw = required(fields, "supervisorAbiRequired");
        int abi;
        try {
            abi = Integer.parseInt(abiRaw);
        } catch (NumberFormatException e) {
            throw new ProtocolViolation(MalformedKind.BAD_TYPE, "supervisorAbiRequired 不是 int 范围整数: " + abiRaw);
        }
        require(abi >= 1, MalformedKind.BAD_TYPE, "supervisorAbiRequired 必须 ≥ 1");
        return new Message.Switch(
                required(fields, "targetJar"), sha256, required(fields, "version"),
                required(fields, "planId"), abi);
    }

    // ---- 转义（协议值的唯一转义真相源，ControlLine 同表共用） ----

    static String escape(String value) {
        Objects.requireNonNull(value, "value");
        StringBuilder sb = new StringBuilder(value.length() + 8);
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '\\':
                    sb.append("\\\\");
                    break;
                case ' ':
                    sb.append("\\s");
                    break;
                case '\n':
                    sb.append("\\n");
                    break;
                case '\r':
                    sb.append("\\r");
                    break;
                case '\t':
                    sb.append("\\t");
                    break;
                default:
                    sb.append(c);
            }
        }
        return sb.toString();
    }

    /** 反转义；非转义表内的 {@code \x} 或结尾悬空 {@code \} 报 BAD_ESCAPE（调用方收敛为 MALFORMED）。 */
    static String unescape(String value) {
        if (value.indexOf('\\') < 0) {
            return value;
        }
        StringBuilder sb = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c != '\\') {
                sb.append(c);
                continue;
            }
            if (i + 1 >= value.length()) {
                throw new ProtocolViolation(MalformedKind.BAD_ESCAPE, "值以悬空反斜杠结尾: " + value);
            }
            char next = value.charAt(++i);
            switch (next) {
                case '\\':
                    sb.append('\\');
                    break;
                case 's':
                    sb.append(' ');
                    break;
                case 'n':
                    sb.append('\n');
                    break;
                case 'r':
                    sb.append('\r');
                    break;
                case 't':
                    sb.append('\t');
                    break;
                default:
                    throw new ProtocolViolation(MalformedKind.BAD_ESCAPE, "未知转义 \\" + next);
            }
        }
        return sb.toString();
    }

    // ---- 内部 ----

    /**
     * EXIT message 上限（README §3 冻结契约：≤1024 字符，不得含凭据）。
     * 公开给 core 端宣告方在编码前截断共用同一常量（两端各持一份必漂移）。
     */
    public static final int MAX_MESSAGE_CHARS = 1024;

    private static final char SOH = '\u0001';

    /** 编码方向值域把关：非法直接 IAE（自家代码 bug 启动即炸，与解码方向的常态防御分离）。 */
    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new IllegalArgumentException(message);
        }
    }

    /** 解码方向值域把关：带结构化 kind，由 tryParse 收敛为 MALFORMED。 */
    private static void require(boolean condition, MalformedKind kind, String message) {
        if (!condition) {
            throw new ProtocolViolation(kind, message);
        }
    }

    private static boolean isSha256(String value) {
        if (value == null || value.length() != 64) {
            return false;
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            boolean isLowerHex = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f');
            if (!isLowerHex) {
                return false;
            }
        }
        return true;
    }

    /** 身份键取值：缺失 MISSING_KEY、空串 EMPTY_VALUE——空串与缺键同罪。 */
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

    private static long requiredLong(Map<String, String> fields, String key) {
        String value = required(fields, key);
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException e) {
            throw new ProtocolViolation(MalformedKind.BAD_TYPE, "键 " + key + " 的值不是整数: " + value);
        }
    }

    /** pid / ts / bootMs 共用的值域：long ≥ 0。 */
    private static long requiredNonNegativeLong(Map<String, String> fields, String key) {
        long value = requiredLong(fields, key);
        require(value >= 0, MalformedKind.BAD_TYPE, key + " 必须 ≥ 0");
        return value;
    }
}
