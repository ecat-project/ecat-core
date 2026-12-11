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

import java.io.PrintStream;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

/**
 * supervisor 进程的事件日志：stdout 直写、零日志框架。supervisor 是独立 JVM（-Xmx16m 薄进程，
 * 引导层只给它 java.*），带 logback 就违背薄壳前提；事件行（core 起停、宣告、畸形）与经
 * {@link #forward(String)} 原样转发的 core 输出共写同一个 System.out，落点即运维既有采集口
 * （journalctl / NSSM AppStdout / start-edge.sh 的 core-api.log），格式
 * {@code [supervisor] <ISO 本地时间> <INFO|WARN|ERROR> <消息>} 与 core 日志行一查即分。
 *
 * <p>写与转发都在当前输出流的监视器上加锁：同一时刻只有一方在写，事件行与转发行不撕裂
 * （core 端对 System.out 的写方同样整行加锁，两侧约定成环）。消息压平成单行是行式日志的
 * 格式不变量——EXIT message、异常消息天然可能带换行，不压平会把一行事件写成多行假日志。
 */
public final class SupervisorLog {

    /** 测试缝（包内可见）：null = 用 System.out；注入后事件行与转发行都落到注入流。 */
    private static volatile PrintStream overrideOutput;

    private static final DateTimeFormatter TIMESTAMP = DateTimeFormatter.ISO_LOCAL_DATE_TIME;

    private SupervisorLog() {
    }

    /** 事件行前缀：与 core 自身日志区分的唯一标记。 */
    private static final String PREFIX = "[supervisor] ";

    /** 常规事件（起停、宣告、身份）。 */
    public static void info(String message) {
        write("INFO", message);
    }

    /** 可容忍异常：畸形协议行、runId 不符丢弃、管道断等。 */
    public static void warn(String message) {
        write("WARN", message);
    }

    /** 必须人工介入的异常：强杀无效、三振停机等。 */
    public static void error(String message) {
        write("ERROR", message);
    }

    /**
     * core 的普通输出行原样转发（泵线程调用）：一字不改、不加前缀——core 的日志目的地
     * 在受护前后必须一字不变（透明转发是协议能混在 stdout 里的前提）。「一字不改」的成立
     * 条件：字符序列逐字符不变（readLine 归一换行，按行内容成立），字节层面由进程入口的
     * 编码契约兜住——服务形态（重定向 / 管道）下 stdout 已被
     * {@link com.ecat.core.SupervisorBootstrap#pinRedirectedStdStreamsToUtf8} 钉成 UTF-8，
     * core 侧日志恒 UTF-8（logback 控制台 appender 未设 charset，靠部署配方
     * -Dfile.encoding=UTF-8 成立），转发行与 core 输出行内容一致；交互控制台按控制台编码显示。
     */
    static void forward(String line) {
        PrintStream out = out();
        synchronized (out) {
            out.println(line);
        }
    }

    /** 测试缝：注入输出流（传 null 恢复 System.out）。 */
    static void setOutput(PrintStream stream) {
        overrideOutput = stream;
    }

    private static void write(String level, String message) {
        PrintStream out = out();
        String line = PREFIX + TIMESTAMP.format(LocalDateTime.now()) + " " + level + " " + singleLine(message);
        synchronized (out) {
            out.println(line);
        }
    }

    /** 默认实时读 System.out（不缓存引用）：跟随运行期重定向（surefire / 壳的包装）。 */
    private static PrintStream out() {
        PrintStream stream = overrideOutput;
        return stream != null ? stream : System.out;
    }

    /** 消息里的换行压平为字面 \n / \r，保证一行事件始终一行。 */
    private static String singleLine(String message) {
        if (message.indexOf('\n') < 0 && message.indexOf('\r') < 0) {
            return message;
        }
        return message.replace("\n", "\\n").replace("\r", "\\r");
    }
}
