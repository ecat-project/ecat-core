package com.ecat.core.Supervisor;

/**
 * core 终止的原因类别——决定 supervisor 是否采信宣告（意图优先：主动终止按自己的意图解释，README §1.5）。
 * 除 {@link #PROCESS_EXIT} 外一律不读宣告（README §1.5）。
 */
public enum TerminationCause {
    /** core 进程自己退出：宣告可采信（无宣告按 UNCLASSIFIED 归类，是定义不是猜测）。 */
    PROCESS_EXIT,
    /** 运维 stop / 停机信号驱动：一切失败评估停止，直接走停机。 */
    STOP,
    /** 心跳超时判定卡死：supervisor 主动硬杀，不读宣告（core 若补写 25 也按 HUNG）。 */
    HUNG,
    /** 启动超时判定：bootOkTimeoutMs 内未收到 BOOT_OK，supervisor 主动硬杀，不读宣告。 */
    BOOT_TIMEOUT,
    /** P2 升级切换流程主动重启 core。 */
    SWITCH
}
