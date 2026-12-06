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

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.function.LongSupplier;

import com.ecat.core.Supervisor.Protocol.ControlLine;
import com.ecat.core.Supervisor.Protocol.MalformedKind;
import com.ecat.core.Supervisor.Protocol.Message;

/**
 * 一次 core 启动的通道：持有该进程的 stdin 写端与 stdout 读端，起 {@link ProtocolReader} 泵线程，
 * 把泵解出的协议消息收敛为线程安全状态（最近心跳、RUN / BOOT_OK 身份、EXIT 宣告、SWITCH 请求、
 * 畸形计数），并把控制行（STOP / CONTEXT）写回 core。一次启动对应一个实例，重起新建——
 * 状态随实例生灭，判定层（loop / watchdog）只读本实例，无跨轮残留。
 *
 * <p>线程模型：泵线程是唯一写状态的写者，loop 是读者，状态一把锁；send 的 stdin 写入单独同步
 * （CoreChannel 单写者 + flush，防半行）。runId 不符的带身份消息一律丢弃并 WARN——旧轮消息
 * 混进新轮会让判定层把身份张冠李戴，宁缺勿错。
 */
public final class CoreChannel {

    /** 优雅停机等泵收尾的上限（毫秒）：EOF 已到时泵本就该结束，超时说明读卡住，不再拖停机链。 */
    private static final long PUMP_FINISH_JOIN_MS = 2000L;

    /** 原样行进日志前的截断上限（字符）：超长行（坏数据）不该把事件日志撑爆。 */
    private static final int LOG_LINE_MAX_CHARS = 200;

    private final String runId;
    private final BufferedWriter stdin;
    private final Thread pumpThread;
    private final Object stateLock = new Object();
    /**
     * 到达时刻的时钟系：与判定方（loop / watchdog）同用一只钟。记录时刻若自走墙钟而判定用注入钟，
     * 两个钟系一混，时刻会被顶进远未来或远古——心跳停滞判 HUNG、宣告后停机超时全部失真。
     */
    private final LongSupplier clock;

    // ---- 通道状态（stateLock 内读写；初值 = 从未收到） ----
    private long lastHeartbeatAt = -1;
    private String runLineRunId;
    private long runPid = -1;
    private String runJar;
    private String runVersion;
    private String bootOkRunId;
    private String bootOkJar;
    private String bootOkVersion;
    private long bootOkAt = -1;
    private boolean exitLineSeen;
    private Long declaredExitAt;
    private ExitDeclaration declaredExit;
    private boolean declaredExitMalformed;
    private Message.Switch switchRequest;
    private int malformedCount;

    /**
     * 构造即起泵（daemon，{@code ecat-supervisor-pump}）：管道是活的，晚了就积压。
     * 泵线程在所有字段就位后最后一个动作启动。到达时刻用墙钟（生产形态）。
     */
    public CoreChannel(String runId, OutputStream stdin, InputStream stdout) {
        this(runId, stdin, stdout, System::currentTimeMillis);
    }

    /** 测试缝：注入与判定方一致的时钟，保证「记录时刻」与「判定时刻」同一钟系。 */
    CoreChannel(String runId, OutputStream stdin, InputStream stdout, LongSupplier clock) {
        this.runId = Objects.requireNonNull(runId, "runId");
        Objects.requireNonNull(stdin, "stdin");
        Objects.requireNonNull(stdout, "stdout");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.stdin = new BufferedWriter(new OutputStreamWriter(stdin, StandardCharsets.UTF_8));
        this.pumpThread = new Thread(new ProtocolReader(stdout, this), "ecat-supervisor-pump");
        this.pumpThread.setDaemon(true);
        this.pumpThread.start();
    }

    /**
     * 写控制行（UTF-8 + 换行 + flush）：core 已死时管道写必然 IOException——那是「STOP 送不到」
     * 的诚实结果，WARN 一行并返回 false，让调用方按自己的意图处置（绝不把失败伪装成成功）。
     */
    public boolean send(ControlLine line) {
        Objects.requireNonNull(line, "line");
        try {
            synchronized (this) {
                stdin.write(line.encode());
                stdin.write('\n');
                stdin.flush();
            }
            return true;
        } catch (IOException e) {
            SupervisorLog.warn("控制行写入失败（core 管道已断，core 可能已死）: " + e.getMessage());
            return false;
        }
    }

    /**
     * 进程退出后的收尾：等泵读到 EOF 自然结束（上限 {@link #PUMP_FINISH_JOIN_MS}），再关 stdin。
     * 停机日志能不能全部转发取决于泵是否排空到最后，所以先等泵、后关管道。泵超时未结束也不再等
     * （daemon 线程不阻塞 supervisor 退出）；stdin 关闭失败即管道已断的合法边界（core 已死），
     * 不改变任何状态。
     */
    public void finish() {
        try {
            pumpThread.join(PUMP_FINISH_JOIN_MS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt(); // 收尾义务不因中断免除：置回标记后继续关 stdin
        }
        try {
            synchronized (this) {
                stdin.close();
            }
        } catch (IOException e) {
            // core 已死时管道写端关闭可能报错——管道反正已断，close 的失败无可挽回也无需上报
        }
    }

    // ---- 泵回调（包内可见，ProtocolReader 调用） ----

    void onRun(Message.Run m) {
        if (!runId.equals(m.getRunId())) {
            SupervisorLog.warn("RUN runId 不符，丢弃: 期望=" + runId + " 实际=" + m.getRunId());
            return;
        }
        synchronized (stateLock) {
            runLineRunId = m.getRunId();
            runPid = m.getPid();
            runJar = m.getJar();
            runVersion = m.getVersion();
        }
        SupervisorLog.info("RUN runId=" + m.getRunId() + " pid=" + m.getPid()
                + " jar=" + m.getJar() + " version=" + m.getVersion());
    }

    /** 记泵读到 HB 的时刻（本地时钟）：线上的 ts 是 core 的钟，陈旧判定必须用单一时钟系。 */
    void onHeartbeat(Message.Heartbeat m) {
        synchronized (stateLock) {
            lastHeartbeatAt = clock.getAsLong();
        }
    }

    void onBootOk(Message.BootOk m) {
        if (!runId.equals(m.getRunId())) {
            SupervisorLog.warn("BOOT_OK runId 不符，丢弃: 期望=" + runId + " 实际=" + m.getRunId());
            return;
        }
        synchronized (stateLock) {
            bootOkRunId = m.getRunId();
            bootOkJar = m.getJar();
            bootOkVersion = m.getVersion();
            bootOkAt = clock.getAsLong();
        }
        SupervisorLog.info("BOOT_OK runId=" + m.getRunId() + " bootMs=" + m.getBootMs()
                + " version=" + m.getVersion());
    }

    void onExit(Message.Exit m) {
        synchronized (stateLock) {
            exitLineSeen = true;
            declaredExitAt = clock.getAsLong();
            declaredExit = ExitDeclaration.of(m.getReason(), m.getCode(), m.getMessage());
        }
        // message 不进事件行：可含换行与长文本，reason + code 已足够定位（详情看 core 自身日志）
        SupervisorLog.info("EXIT reason=" + m.getReason().name() + " code=" + m.getCode());
    }

    void onExitMalformed(MalformedKind kind) {
        synchronized (stateLock) {
            // 畸形宣告同样记「见过 EXIT 行」并开启停机超时计时：core 有意退出却卡死时，HB 照跳
            // （HUNG 抓不到）、boot 超时已过——计时是防永久挂起的唯一防线，不看行能否解析
            exitLineSeen = true;
            declaredExitAt = clock.getAsLong();
            declaredExitMalformed = true;
        }
        SupervisorLog.warn("EXIT 宣告行无法解析 kind=" + kind.name() + "（按「core 未宣告」处置，"
                + "但与真正的未宣告可区分）");
    }

    void onSwitch(Message.Switch m) {
        synchronized (stateLock) {
            switchRequest = m;
        }
        SupervisorLog.info("SWITCH targetJar=" + m.getTargetJar() + " version=" + m.getVersion()
                + " planId=" + m.getPlanId() + " supervisorAbiRequired=" + m.getSupervisorAbiRequired());
    }

    void onMalformed(MalformedKind kind, String rawLine) {
        synchronized (stateLock) {
            malformedCount++;
        }
        SupervisorLog.warn("协议行无法解析 kind=" + kind.name() + " 原行=" + truncate(rawLine));
    }

    // ---- 状态读（loop / watchdog 用） ----

    /** 泵读到最近一条 HB 的时刻（毫秒）；-1 = 从未收到。 */
    public long lastHeartbeatAt() {
        synchronized (stateLock) {
            return lastHeartbeatAt;
        }
    }

    public String runLineRunId() {
        synchronized (stateLock) {
            return runLineRunId;
        }
    }

    public long runPid() {
        synchronized (stateLock) {
            return runPid;
        }
    }

    public String runJar() {
        synchronized (stateLock) {
            return runJar;
        }
    }

    public String runVersion() {
        synchronized (stateLock) {
            return runVersion;
        }
    }

    public String bootOkRunId() {
        synchronized (stateLock) {
            return bootOkRunId;
        }
    }

    public String bootOkJar() {
        synchronized (stateLock) {
            return bootOkJar;
        }
    }

    public String bootOkVersion() {
        synchronized (stateLock) {
            return bootOkVersion;
        }
    }

    /** 泵读到 BOOT_OK 行的时刻（毫秒）；-1 = 从未收到。 */
    public long bootOkAt() {
        synchronized (stateLock) {
            return bootOkAt;
        }
    }

    /** 是否见过 EXIT 形行（含解析失败的畸形行——畸形不是没宣告过，只是宣告读不懂）。 */
    public boolean exitLineSeen() {
        synchronized (stateLock) {
            return exitLineSeen;
        }
    }

    /**
     * 泵读到 EXIT 形行的时刻（毫秒）；null = 从未收到。任何 EXIT 形行（含解析失败的畸形行）
     * 都开始计时：这是「宣告后停机卡死」的防挂起防线，与该行能否按其评估无关——畸形行超时
     * 强杀后按未宣告评估（无完整宣告可依）。与 {@link #exitLineSeen()} 同锁同义更新。
     */
    public Long declaredExitAt() {
        synchronized (stateLock) {
            return declaredExitAt;
        }
    }

    /** 完整解析出的退出宣告；null = 无宣告（含「宣告过但无法解析」——后者看 {@link #declaredExitMalformed()}）。 */
    public ExitDeclaration declaredExit() {
        synchronized (stateLock) {
            return declaredExit;
        }
    }

    /** 是否见过解析失败的 EXIT 形行（「core 宣告过但行坏了」，与「core 未宣告」是两种事故）。 */
    public boolean declaredExitMalformed() {
        synchronized (stateLock) {
            return declaredExitMalformed;
        }
    }

    /** 最近一次 SWITCH 请求；null = 未收到。 */
    public Message.Switch switchRequest() {
        synchronized (stateLock) {
            return switchRequest;
        }
    }

    public int malformedCount() {
        synchronized (stateLock) {
            return malformedCount;
        }
    }

    /** 泵线程是否还在（测试与排障用：finish 前泵应活着，EOF 后应结束）。 */
    boolean pumpAlive() {
        return pumpThread.isAlive();
    }

    private static String truncate(String line) {
        if (line.length() <= LOG_LINE_MAX_CHARS) {
            return line;
        }
        return line.substring(0, LOG_LINE_MAX_CHARS) + "…(共 " + line.length() + " 字符)";
    }
}
