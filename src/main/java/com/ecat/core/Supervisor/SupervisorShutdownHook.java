package com.ecat.core.Supervisor;

import java.util.concurrent.TimeUnit;

import com.ecat.core.Supervisor.Protocol.ControlLine;

/**
 * supervisor 停机 hook：SIGTERM / Ctrl+C / System.exit 触发——入口先取**单一截止时刻**
 * （now + stopTimeoutMs），此后「有界等主循环收尾」与「等 core 退出」共用同一份总预算：
 * 先等用掉多少、后等只剩多少。两段各给一份全额会让最坏时间线翻倍（110s + 110s + kill 宽限 +
 * 强杀等待 + 泵收尾 ≈ 232s），顶穿壳的 TimeoutStopSec=130；共用一份后上界回到 122s。
 *
 * <p>动作序列：置 {@code stopping}（评估从此冻结，loop 不可能再拉起 core）→ 写 STOP（优雅停机
 * 唯一通道，绝不把 destroy 当停机——JDK 8 下 destroy 即关管道，core 的停机日志与 EXIT 宣告全部
 * 丢失）→ 等 core 退出 ≤剩余预算 → 超时才强杀（丢日志换活性的显式取舍）→ 收尾通道（先等泵排空
 * 再关 stdin）。等待期间泵线程持续排空 core 的停机日志，流不关（停机日志能不能全数转发就看它）。
 *
 * <p>竞态窗：SIGTERM 可能落在 loop 不可中断的起进程调用里——此刻句柄为空，或上一轮句柄的进程已死，
 * 而 loop 正把新 core 拉起来。两种情形都必须有界等主循环结束再重读句柄，确认「loop 已结束且无存活
 * 进程」才返回，否则刚拉起的 core 没人发 STOP、没人等待。等满预算主循环仍未收场时按真实状态记
 * 日志（无从确认「已结束」），放弃等待——残余 core 由 stdin EOF 自退兜底。
 */
public final class SupervisorShutdownHook implements Runnable {

    private final SupervisorLoop loop;
    private final SupervisorConfig config;

    public SupervisorShutdownHook(SupervisorLoop loop, SupervisorConfig config) {
        this.loop = loop;
        this.config = config;
    }

    @Override
    public void run() {
        // 单一截止时刻：两段等待的总量上限，单调钟（nanoTime）不被 NTP 跳变拉长或缩短
        long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(config.getStopTimeoutMs());
        loop.markStopping();
        SupervisorLoop.RoundHandle handle = loop.currentRound();
        boolean loopSettled = true;
        if (handle == null || !handle.process.isAlive()) {
            // 句柄为空（起进程调用未返回）或进程已死（loop 可能正在换轮）：有界等主循环收完再重读。
            // loop 从未运行或已退出时该等待即刻返回
            loopSettled = loop.awaitFinishedUntil(deadlineNanos);
            handle = loop.currentRound();
        }
        if (handle == null) {
            if (loopSettled) {
                SupervisorLog.info("停机 hook：core 尚未启动（主循环已确认结束），无停机动作");
            } else {
                // 等满预算主循环仍未收场（多半还卡在起进程调用里）：句柄未出现，无从停起，
                // 只能放弃——谎称「已确认结束」会把排障引向错误方向
                SupervisorLog.error("停机 hook：停机预算耗尽时主循环仍未结束（起进程窗口内），句柄未出现，"
                        + "已放弃等待；残余 core 由 stdin EOF 自退兜底");
            }
            return;
        }
        if (!handle.process.isAlive()) {
            SupervisorLog.info("停机 hook：core 已退出，仅收尾通道");
            handle.channel.finish();
            return;
        }
        if (loop.isRoundAbandoned()) {
            // 该轮 core 已被主循环放弃（两轮强杀仍存活）：STOP 写不进死管道、等也等不来退出，
            // 重做整套动作只是白耗预算——记一行即返回，进程随 supervisor 退出由服务管理器收尾
            SupervisorLog.error("停机 hook：该轮 core 已被主循环放弃（两轮强杀仍存活），跳过 STOP 与等待，"
                    + "进程随本 JVM 退出由 stdin EOF / 服务管理器收尾");
            return;
        }
        long coreWaitMs = Math.max(0L, TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime()));
        SupervisorLog.info("停机 hook：发送 STOP（优雅停机唯一通道），等待 core 退出 ≤ " + coreWaitMs
                + "ms（剩余停机预算）");
        boolean sent = handle.channel.send(ControlLine.stop());
        if (!sent) {
            // 不以「已发 STOP」自居：写失败说明管道已断（core 可能已死或正退出），继续等退出确认，
            // 超时仍由强杀兜底——静默当作发送成功会让下面对「超时强杀」的语义失真
            SupervisorLog.error("STOP 未能写入 core 管道（core 可能已死或管道断裂）：继续等待退出，超时按强杀兜底");
        }
        boolean exited;
        try {
            exited = handle.process.waitFor(coreWaitMs);
        } catch (InterruptedException interrupted) {
            // 不复原中断标记：复原会让下面强杀内部的 waitFor 立即自抛，强杀形同虚设；
            // hook 是进程最后的代码，中断标记已无意义
            SupervisorLog.error("停机等待被中断，立即强杀");
            forceKill(handle);
            handle.channel.finish();
            return;
        }
        if (!exited) {
            SupervisorLog.error("core 超过剩余停机预算 " + coreWaitMs + "ms 未退出，强杀（丢日志换活性）");
            forceKill(handle);
        }
        handle.channel.finish();
        SupervisorLog.info("停机 hook 完成：core 已退出，通道收尾完毕");
    }

    private void forceKill(SupervisorLoop.RoundHandle handle) {
        try {
            int exitCode = handle.process.kill(config.getKillGraceMs());
            if (exitCode < 0) {
                // -1 = 两轮强杀后仍存活：无退出码可读（真实 Process 对存活进程读退出码会抛
                // IllegalThreadStateException）。hook 记 error 后返回，进程随 supervisor 退出由
                // stdin EOF / 服务管理器收尾——绝不当作「已退出」打成功日志
                SupervisorLog.error("强杀后 core 仍存活（kill 返回 -1，无退出码可读）：supervisor 无法处置，"
                        + "core 将随本进程退出由 stdin EOF 自退或由服务管理器收尾");
                return;
            }
            SupervisorLog.error("强杀完成，core 退出码=" + exitCode);
        } catch (InterruptedException interrupted) {
            SupervisorLog.error("强杀等待也被中断，放弃等待（进程即将随 JVM 终止）");
        }
    }
}
