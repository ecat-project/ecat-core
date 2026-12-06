package com.ecat.core.Supervisor.archprobe;

/**
 * ArchUnit 探针：替位 SupervisorBootstrap，故意直接引用 supervisor 实现类
 * （SupervisorPolicy 字段）——证明「引导层只许按名字反射、不许直接引用实现类」这条 should 有牙。
 * 仅由 SupervisorArchTest 探针测试单独导入。
 */
public class SupervisorBootstrapProbe {

    public com.ecat.core.Supervisor.SupervisorPolicy policy;
}
