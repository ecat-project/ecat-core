package com.ecat.core.Startup;

/**
 * 启动前置检查：一条独立的运行环境要求。
 *
 * <p>实现类只负责三件事——叫什么（{@link #name()}）、怎么验（{@link #verify()}）、不合格怎么修
 * （异常消息里写清实际值与修法，首行英文、次行中文：ASCII 控制台上英文那行也读得到）。
 * 跑的顺序、失败怎么汇总、退出码怎么定，都交给 {@link StartupPreflight}，实现类不管。</p>
 *
 * <p>新增一条环境要求 = 实现本接口 + 在 {@link StartupPreflight#checks()} 登记一行，{@code EcatCore.main} 不改。</p>
 */
public interface StartupCheck {

    /** 检查名，报告里用于定位，如"JVM 路径编码"。 */
    String name();

    /**
     * 验证；不合格抛 {@link StartupEnvironmentException}。
     * 只读环境、不改环境：检查里不做"顺手修一下"的事，修法留给人按消息去改部署。
     */
    void verify() throws StartupEnvironmentException;
}
