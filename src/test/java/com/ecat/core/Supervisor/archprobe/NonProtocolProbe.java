package com.ecat.core.Supervisor.archprobe;

/**
 * ArchUnit 探针：故意违反「Supervisor 非 Protocol 部分不依赖 core 其他包」——
 * 字段类型指向 com.ecat.core 包根的 EcatCore。仅由 SupervisorArchTest 的探针测试单独导入
 * （正式规则经 DO_NOT_INCLUDE_TESTS 只导入 main 类，不受本类污染），断言规则真的会红。
 */
public class NonProtocolProbe {

    public com.ecat.core.EcatCore core;
}
