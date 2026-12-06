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

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;

import com.ecat.core.Supervisor.Protocol.Message;
import com.ecat.core.Supervisor.Protocol.ParseResult;
import com.ecat.core.Supervisor.Protocol.ProtocolCodec;

/**
 * 协议泵：core stdout 的唯一读者。按行读（UTF-8）、切分、分流——行首 SOH 的交
 * {@link ProtocolCodec} 变成协议消息回调通道，空行丢弃（core 端先写一个换行保证协议行行首），
 * 其余原样转发（core 日志目的地在受护前后一字不变）。读到 EOF 或 IOException（进程被杀、
 * 管道断）即结束：daemon 线程，不阻塞 supervisor 退出。
 *
 * <p>泵必须排空到 EOF：stdout 管道只有 64KB，停机期间 core 还在写日志，读者一停 core 就
 * 卡死在写日志上（实测教训）。所以即便 supervisor 已决定放弃这轮 core，泵也活着排空，
 * 直到管道自然 EOF。
 */
final class ProtocolReader implements Runnable {

    /** EXIT 形畸形行的判定前缀（行首 SOH + EXIT）。SOH 在 ProtocolCodec 内私有，此处按线格式字面。 */
    private static final String EXIT_LINE_PREFIX = "\u0001EXIT";

    private final InputStream stdout;
    private final CoreChannel channel;

    ProtocolReader(InputStream stdout, CoreChannel channel) {
        this.stdout = stdout;
        this.channel = channel;
    }

    @Override
    public void run() {
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(stdout, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                handleLine(line);
            }
            SupervisorLog.info("core stdout 已到 EOF，泵线程结束");
        } catch (IOException e) {
            // 进程被杀 / 管道断时读侧必然异常，与 EOF 同为泵的常态退出路径（届时 core 已不在）
            SupervisorLog.warn("core stdout 读取中断，泵线程结束: " + e.getMessage());
        }
    }

    private void handleLine(String line) {
        ParseResult<Message> parsed = ProtocolCodec.tryParse(line);
        switch (parsed.getKind()) {
            case NOT_PROTOCOL:
                if (!line.isEmpty()) {
                    SupervisorLog.forward(line);
                }
                return;
            case MESSAGE:
                dispatch(parsed.getValue());
                return;
            case MALFORMED:
                channel.onMalformed(parsed.getMalformedKind(), line);
                if (line.startsWith(EXIT_LINE_PREFIX)) {
                    // core 试图宣告退出但行坏了：与「core 未宣告」区分开，这是「宣告过但无法解析」
                    channel.onExitMalformed(parsed.getMalformedKind());
                }
                return;
            default:
                throw new IllegalStateException("未知解析形态: " + parsed.getKind());
        }
    }

    /** 五类消息各自回调通道（状态与日志都在通道侧，泵只认路）。 */
    private void dispatch(Message value) {
        if (value instanceof Message.Run) {
            channel.onRun((Message.Run) value);
        } else if (value instanceof Message.Heartbeat) {
            channel.onHeartbeat((Message.Heartbeat) value);
        } else if (value instanceof Message.BootOk) {
            channel.onBootOk((Message.BootOk) value);
        } else if (value instanceof Message.Exit) {
            channel.onExit((Message.Exit) value);
        } else if (value instanceof Message.Switch) {
            channel.onSwitch((Message.Switch) value);
        } else {
            throw new IllegalStateException("未知协议消息类型: " + value.getClass().getName());
        }
    }
}
