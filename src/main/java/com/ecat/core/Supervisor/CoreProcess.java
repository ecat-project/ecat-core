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

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;

/**
 * core 子进程包装：只管进程机制（起、等、问退出码、强杀），协议与状态归 {@link CoreChannel}。
 * 三条流的接线是安全前提：stdin / stdout 必须是 PIPE（STOP 通道与协议通道的物理前提），
 * stderr 直通（不经 supervisor，少一个泵且堆栈打印不依赖守护活着）；工作目录继承部署根。
 *
 * <p>本类刻意不提供「优雅停机」方法：JDK 8 的 {@code destroy()} 会立即关闭双向管道，core 的
 * 停机日志与 EXIT 宣告会全部丢失——优雅路径只有往 stdin 写 STOP（由持有管道的
 * {@link CoreChannel#send} 负责）。{@link #kill(long)} 仅供卡死 / 超时强杀，那是丢日志换活性的
 * 显式取舍。
 */
public class CoreProcess {

    /** destroyForcibly 之后的等待上限（秒）：强杀都无效属极端环境（僵尸 / 权限），不再无限等。 */
    private static final long FORCE_KILL_WAIT_MS = 5000L;

    private final Process process;

    /**
     * 包内可见构造：生产装配固定走 {@link #start}；测试子类（SupervisorLoopTest 等）用它注入
     * 脚本化假进程覆写 isAlive / waitFor / exitValue / kill，不起真 JVM。
     */
    CoreProcess(Process process) {
        this.process = Objects.requireNonNull(process, "process");
    }

    /**
     * 按规格起 core：环境追加 {@code ECAT_SUPERVISOR=1}（core 端受护开关）、
     * {@code ECAT_RUN_ID}（本次启动身份，core 报 RUN / BOOT_OK 时回带）与
     * {@code ECAT_SUPERVISOR_ABI}（本实现 ABI，§4.5 三档生效——新核据此判断运行中的
     * supervisor 是否够新，决定切换成功后是否请求让位）。
     * runId 校验由 {@code spec.command(runId)} 承担（同一身份键，两处入口只把关一次）。
     */
    public static CoreProcess start(CoreLaunchSpec spec, String runId) throws IOException {
        Objects.requireNonNull(spec, "spec");
        ProcessBuilder builder = new ProcessBuilder(spec.command(runId));
        builder.redirectInput(ProcessBuilder.Redirect.PIPE);
        builder.redirectOutput(ProcessBuilder.Redirect.PIPE);
        builder.redirectError(ProcessBuilder.Redirect.INHERIT);
        applySupervisorEnvironment(builder.environment(), runId);
        return new CoreProcess(builder.start());
    }

    /** 受护契约的环境注入（包内缝，单测直验）：三键一个来源，CoreProcess.start 只装配不拼接。 */
    static void applySupervisorEnvironment(Map<String, String> env, String runId) {
        env.put("ECAT_SUPERVISOR", "1");
        env.put("ECAT_RUN_ID", runId);
        env.put("ECAT_SUPERVISOR_ABI", Integer.toString(SupervisorMain.SUPERVISOR_ABI));
    }

    public boolean isAlive() {
        return process.isAlive();
    }

    /** 限时等待退出；中断属调用方的停机路径事务，显式上抛不打断语义。 */
    public boolean waitFor(long timeoutMs) throws InterruptedException {
        return process.waitFor(timeoutMs, TimeUnit.MILLISECONDS);
    }

    /** 进程实际退出码——只进日志不参与判定（判定以 EXIT 宣告为准）。 */
    public int exitValue() {
        return process.exitValue();
    }

    /** core 的 stdin 写端（PIPE）。 */
    public OutputStream stdin() {
        return process.getOutputStream();
    }

    /** core 的 stdout 读端（PIPE，协议行与日志行混流，由泵切分）。 */
    public InputStream stdout() {
        return process.getInputStream();
    }

    /**
     * 强杀（仅卡死 / 超时）：先 {@code destroy()} 给 core 一个自行了断的宽限窗（停机 hook 可能
     * 正在跑收尾），到点仍活再 {@code destroyForcibly()}；宽限值由调用方传入（它是守护策略阈值，
     * 不属进程机制）。返回退出码；两轮之后仍活返回 -1（JDK 8 无法再进一步，调用方记 error 后
     * 继续走自己的流程，绝不等死）。
     */
    public int kill(long killGraceMs) throws InterruptedException {
        process.destroy();
        if (process.waitFor(killGraceMs, TimeUnit.MILLISECONDS)) {
            return process.exitValue();
        }
        process.destroyForcibly();
        if (process.waitFor(FORCE_KILL_WAIT_MS, TimeUnit.MILLISECONDS)) {
            return process.exitValue();
        }
        return -1;
    }
}
