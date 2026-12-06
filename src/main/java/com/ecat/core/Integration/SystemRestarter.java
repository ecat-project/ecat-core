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

package com.ecat.core.Integration;

import java.util.function.IntConsumer;

import com.ecat.core.Supervision.CoreSidecar;
import com.ecat.core.Supervisor.Protocol.ExitReason;
import com.ecat.core.Utils.Log;
import com.ecat.core.Utils.LogFactory;

/**
 * 系统重启管理器
 *
 * <p>负责优雅地重启 ECAT Core 系统：退出前先经守护管道宣告退出原因
 * （{@code EXIT reason=… code=…}，首写胜出），再以 reason 配对码退出。
 * 受护形态（{@code --supervisor} 启动）下 supervisor 读取宣告并按原因处置——
 * 21=立即重起、22=升级切换（P2）——core 秒级回来；纯 core 形态没有 supervisor
 * 接管，进程退出后需人工重启或改用受护形态启动（stderr 有一行交代）。
 *
 * @author coffee
 */
public class SystemRestarter {

    private final Log log;

    /** 退出缝：默认 {@code System::exit}；测试注入记录器，验证宣告与配对码而真进程不死。 */
    private final IntConsumer exiter;

    /** 倒计时睡眠缝：默认 {@code Thread::sleep}；测试注入立即返回替身，用例不真等墙钟。 */
    private final Sleeper sleeper;

    /**
     * 默认重启延迟（秒）
     */
    private static final int DEFAULT_DELAY_SECONDS = 5;

    /**
     * 最小重启延迟（秒）
     */
    private static final int MIN_DELAY_SECONDS = 1;

    /**
     * 最大重启延迟（秒）
     */
    private static final int MAX_DELAY_SECONDS = 300;

    public SystemRestarter() {
        this(System::exit);
    }

    /** 退出缝注入（测试专用）：仅替换 System.exit，其余行为与生产一致。 */
    SystemRestarter(IntConsumer exiter) {
        this(exiter, Thread::sleep);
    }

    /** 退出缝与睡眠缝双注入（测试专用）：倒计时零等待，验证宣告与退出接线。 */
    SystemRestarter(IntConsumer exiter, Sleeper sleeper) {
        this.log = LogFactory.getLogger(getClass());
        this.exiter = exiter;
        this.sleeper = sleeper;
    }

    /** 可替换的单次睡眠（生产 {@code Thread::sleep}，测试替身立即返回）。 */
    @FunctionalInterface
    interface Sleeper {
        void sleep(long millis) throws InterruptedException;
    }

    /**
     * 调度系统重启（默认原因 RESTART_REQUESTED：页内重启）
     *
     * @param delaySeconds 延迟秒数（1-300）
     * @throws IllegalArgumentException 如果延迟时间超出范围
     */
    public void scheduleRestart(int delaySeconds) {
        scheduleRestart(ExitReason.RESTART_REQUESTED, delaySeconds);
    }

    /**
     * 调度系统重启并带退出原因：倒计时后宣告原因、按配对码退出。
     * 受护形态下 supervisor 按原因处置（21=立即重起无退避 / 22=升级切换），纯 core 形态需人工接管。
     *
     * @param reason       退出原因（与码配对，契约见 {@link ExitReason}）
     * @param delaySeconds 延迟秒数（1-300）
     * @throws IllegalArgumentException 如果延迟时间超出范围
     */
    public void scheduleRestart(ExitReason reason, int delaySeconds) {
        if (delaySeconds < MIN_DELAY_SECONDS || delaySeconds > MAX_DELAY_SECONDS) {
            throw new IllegalArgumentException(
                "重启延迟必须在 " + MIN_DELAY_SECONDS + " 到 " + MAX_DELAY_SECONDS + " 秒之间");
        }

        log.info("系统重启已安排（{}），将在 {} 秒后执行", reason.name(), delaySeconds);
        log.warn("系统即将重启，所有未保存的数据可能会丢失");

        Thread restartThread = new Thread(() -> {
            try {
                for (int i = delaySeconds; i > 0; i--) {
                    if (i <= 10 || i % 10 == 0) {
                        log.warn("系统将在 {} 秒后重启...", i);
                    }
                    sleeper.sleep(1000);
                }
                performRestart(reason);
            } catch (InterruptedException e) {
                log.warn("重启调度被中断");
                Thread.currentThread().interrupt();
            }
        }, "SystemRestarter-Thread");

        // 设置为非守护线程，确保重启能够执行
        restartThread.setDaemon(false);
        restartThread.start();
    }

    /**
     * 使用默认延迟（5秒）调度系统重启
     */
    public void scheduleRestart() {
        scheduleRestart(DEFAULT_DELAY_SECONDS);
    }

    /**
     * 立即执行系统重启（默认原因 RESTART_REQUESTED）：宣告后以配对码 21 退出。
     */
    public void performRestart() {
        performRestart(ExitReason.RESTART_REQUESTED);
    }

    /**
     * 立即以指定原因执行系统重启：先经守护管道宣告（首写被占据或无 sidecar 时 stderr
     * 一行人话交代现状），再以 reason 配对码退出；受护形态由 supervisor 接棒重起，
     * 纯 core 形态需人工重启。
     */
    private void performRestart(ExitReason reason) {
        log.info("正在执行系统重启（{}）...", reason.name());
        boolean declared = CoreSidecar.declare(reason, "系统重启：" + reason.name());
        if (CoreSidecar.current() == null) {
            // 纯 core 形态：守护契约无人履行，退出码仍按契约给出，人话交代现状
            System.err.println("重启请求（" + reason.name() + "），以 " + reason.code()
                    + " 退出；当前无 supervisor 接管，需人工重启或以 --supervisor 形态启动");
            log.warn("core 即将以码 {} 退出（无 supervisor 接管，退出后需人工重启）", reason.code());
        } else if (!declared) {
            // 受护形态但首写已被占据（如 EOF 停机链先宣告，重启倒计时随后到点）：
            // 宣告让位于先写者，退出照走，stderr 写明现状不与「无接管」混同
            System.err.println("重启请求（" + reason.name() + "）的宣告已被先写占据（可能正在停机），"
                    + "仍按 " + reason.name() + " 以 " + reason.code() + " 退出");
            log.warn("core 即将以码 {} 退出，等待 supervisor 接棒重起", reason.code());
        } else {
            log.warn("core 即将以码 {} 退出，等待 supervisor 接棒重起", reason.code());
        }
        exiter.accept(reason.code());
    }

    /**
     * 获取默认重启延迟秒数
     *
     * @return 默认延迟秒数
     */
    public static int getDefaultDelaySeconds() {
        return DEFAULT_DELAY_SECONDS;
    }

    /**
     * 获取最小重启延迟秒数
     *
     * @return 最小延迟秒数
     */
    public static int getMinDelaySeconds() {
        return MIN_DELAY_SECONDS;
    }

    /**
     * 获取最大重启延迟秒数
     *
     * @return 最大延迟秒数
     */
    public static int getMaxDelaySeconds() {
        return MAX_DELAY_SECONDS;
    }
}
