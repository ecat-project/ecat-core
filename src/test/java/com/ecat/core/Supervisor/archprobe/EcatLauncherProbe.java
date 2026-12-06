package com.ecat.core.Supervisor.archprobe;

/**
 * ArchUnit 探针：替位「引导入口类」（EcatLauncher / SupervisorBootstrap 尚未落地），
 * 故意持有 EcatCore 字段——证明「引导入口不得触碰 EcatCore」这条 should 有牙。
 * 仅由 SupervisorArchTest 探针测试单独导入；正式 EcatLauncher / SupervisorBootstrap 落地后，
 * 正式规则按真类名把关，本探针保留作为规则牙齿的常态自证。
 */
public class EcatLauncherProbe {

    public com.ecat.core.EcatCore core;
}
