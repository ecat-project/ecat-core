package com.ecat.core.Startup;

/**
 * 运行环境不合格，core 拒绝启动。{@code EcatCore.main} 捕获后把消息写 stderr 并以退出码 3 结束
 * （3 专指环境不合格，与业务启动失败区分，运维一眼能分辨）。
 */
public class StartupEnvironmentException extends IllegalStateException {

    public StartupEnvironmentException(String message) {
        super(message);
    }
}
