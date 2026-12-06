package com.ecat.core.Supervision.archprobe;

/**
 * ArchUnit 探针：故意违反「Supervision 只依赖 Protocol 与 EcatCore 本体」——
 * 字段类型指向 supervisor 实现类 SupervisorPolicy。仅由 SupervisorArchTest 探针测试单独导入，
 * 断言规则真的会红。
 */
public class SupervisionProbe {

    public com.ecat.core.Supervisor.SupervisorPolicy policy;
}
