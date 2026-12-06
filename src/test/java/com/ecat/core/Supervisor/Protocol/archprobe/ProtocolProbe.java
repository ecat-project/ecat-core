package com.ecat.core.Supervisor.Protocol.archprobe;

/**
 * ArchUnit 探针：故意违反「Protocol 只依赖 java.*」——字段类型指向
 * com.ecat.core.Supervisor 包的实现类。仅由 SupervisorArchTest 探针测试单独导入
 * （正式规则只导入 main 类，本测试源码类不污染它），断言规则真的会红。
 */
public class ProtocolProbe {

    public com.ecat.core.Supervisor.SupervisorPolicy policy;
}
