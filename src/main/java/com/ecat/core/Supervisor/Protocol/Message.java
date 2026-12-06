package com.ecat.core.Supervisor.Protocol;

import lombok.Value;

/**
 * 协议消息类型（不可变载体）。core→supervisor stdout 五条消息，线格式见 {@link ProtocolCodec}。
 * 这里只做值载体：值域校验集中在编解码器——线上任何数据必经它把关，避免校验逻辑两处漂移。
 * 两侧进程（Supervisor 与 Supervision.CoreSidecar）只通过本接口类型耦合（依赖 V 字形，README §2）。
 */
public interface Message {

    /** 启动时一次：core 报告进程身份。 */
    @Value
    class Run implements Message {
        String runId;
        long pid;
        String jar;
        String version;
    }

    /** HB 线程每 10 秒一条：ts = epoch ms。 */
    @Value
    class Heartbeat implements Message {
        long ts;
    }

    /** 启动序列走完时一次：bootMs = 从进程起到 BOOT_OK 的毫秒数。 */
    @Value
    class BootOk implements Message {
        String runId;
        String jar;
        String version;
        long bootMs;
    }

    /** 有意退出前一次（首写胜出）：reason 与 code 固定配对（ExitReason 契约）。 */
    @Value
    class Exit implements Message {
        ExitReason reason;
        int code;
        String message;
    }

    /** P2 升级请求：sha256 = 目标 jar 摘要；version 三方一致才算切换成功（README §3）。 */
    @Value
    class Switch implements Message {
        String targetJar;
        String sha256;
        String version;
        String planId;
        int supervisorAbiRequired;
    }
}
