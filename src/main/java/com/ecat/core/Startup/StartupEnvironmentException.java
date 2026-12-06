package com.ecat.core.Startup;

/**
 * 运行环境不合格，core 拒绝启动。{@code EcatCore.main} 捕获后把消息写 stderr 并以退出码 24 结束
 * （24=STARTUP_FAILED，preflight 拒启与启动期异常统一由此码上报，supervisor 计入失败退避）。
 */
public class StartupEnvironmentException extends IllegalStateException {

    public StartupEnvironmentException(String message) {
        super(message);
    }
}
