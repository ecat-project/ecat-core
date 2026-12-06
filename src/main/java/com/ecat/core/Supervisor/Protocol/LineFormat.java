package com.ecat.core.Supervisor.Protocol;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 协议行与控制行共用的 token 切分与 key=value 解析（唯一真相源）：
 * 单空格分隔；多余空格切出空 token 按畸形（两通道同规——线格式由本仓编码器生成，
 * 解码从严不损互操作）；键重复显式拒绝；值统一经 {@link ProtocolCodec#unescape} 反转义。
 */
final class LineFormat {

    private LineFormat() {
    }

    /** 按单空格切 token；空 token（多余空格 / 空串）抛 {@link ProtocolViolation}（BAD_TOKEN）。 */
    static List<String> splitTokens(String body) {
        List<String> tokens = new ArrayList<>(8);
        int start = 0;
        for (int i = 0; i <= body.length(); i++) {
            if (i == body.length() || body.charAt(i) == ' ') {
                if (i == start) {
                    throw new ProtocolViolation(MalformedKind.BAD_TOKEN, "多余空格（空键值对）");
                }
                tokens.add(body.substring(start, i));
                start = i + 1;
            }
        }
        return tokens;
    }

    /** token 流 → 有序字段表；键重复 DUPLICATE_KEY；值反转义，坏转义 BAD_ESCAPE。 */
    static Map<String, String> parseFields(List<String> tokens) {
        Map<String, String> fields = new LinkedHashMap<>();
        for (String token : tokens) {
            int eq = token.indexOf('=');
            if (eq <= 0) {
                throw new ProtocolViolation(MalformedKind.BAD_TOKEN, "键值对缺少 '=' 或键为空: " + token);
            }
            String key = token.substring(0, eq);
            String value = ProtocolCodec.unescape(token.substring(eq + 1));
            if (fields.putIfAbsent(key, value) != null) {
                throw new ProtocolViolation(MalformedKind.DUPLICATE_KEY, "重复键: " + key);
            }
        }
        return fields;
    }
}
