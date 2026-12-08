# ECAT Core

> **工业数据自动化控制系统 - 核心框架**

ECAT Core 是 ECAT 项目的核心框架，为工业监测行业提供开箱即用的自动化控制基础。通过插件化架构，支持快速集成多厂商设备，实现从硬件数据采集、数据清洗、统计分析到自动化流程控制和 AI 决策的全流程能力。

---

## 项目概述

### 什么是 ECAT Project？

ECAT (EcoAutomation) 是一个专注于监测行业数据自动化流程控制的工业级系统。它通过插件化开发模式，让用户能够快速匹配自己的数据自动化控制任务，支持以下核心能力：

- **硬件数据采集** - 支持多协议、多厂商设备的统一接入
- **数据清洗处理** - 内置数据验证、转换和清洗机制
- **统计分析** - 提供丰富的数据统计和分析工具
- **自动化流程控制** - 灵活的规则引擎和任务调度
- **AI 决策支持** - 可扩展的智能算法集成能力

### ECAT Core 的定位

ECAT Core 是整个 ECAT 项目的基础框架，提供：

| 能力 | 描述 |
|------|------|
| **设备管理** | 统一的设备抽象层，支持设备注册、生命周期管理和状态监控 |
| **状态管理** | 强类型不可变状态 `AttrState<T>` 承载工程值、状态、业务单位与 `Class<T>` 值类型——总线/API/持久化的唯一状态真相源 |
| **集成框架** | 插件化架构，支持动态加载和热插拔 |
| **事件总线** | 发布-订阅模式的事件系统，实现模块间松耦合通信 |
| **国际化** | 完整的 i18n 支持，支持多语言切换 |
| **任务调度** | 内置任务管理器，支持定时任务和异步执行 |
| **依赖解析** | 智能的版本兼容性检查和依赖解析 |

### 核心特性

- **工业级控制系统** - 专为环境监测行业设计的开箱即用解决方案
- **开源生态系统** - 通过共建开源生态，快速集成多厂商设备
- **信息合规与安全审计** - 内置合规性检查，满足安全审计要求
- **持续智能化演进** - 不断提升智能和数据驱动能力

---

## 核心架构

### 系统组成

```
┌─────────────────────────────────────────────────────────────┐
│                        ECAT Core                            │
├─────────────────────────────────────────────────────────────┤
│  ┌─────────────┐  ┌─────────────┐  ┌─────────────┐         │
│  │ Integration │  │   Device    │  │    State    │         │
│  │   Manager   │  │  Registry   │  │   Manager   │         │
│  └─────────────┘  └─────────────┘  └─────────────┘         │
│  ┌─────────────┐  ┌─────────────┐  ┌─────────────┐         │
│  │     Bus     │  │     Task    │  │     I18N    │         │
│  │  Registry   │  │   Manager   │  │  Registry   │         │
│  └─────────────┘  └─────────────┘  └─────────────┘         │
├─────────────────────────────────────────────────────────────┤
│                    Integration Plugins                      │
│  ┌──────────┐ ┌──────────┐ ┌──────────┐ ┌──────────┐      │
│  │  Modbus  │ │ Serial   │ │   HTTP   │ │  Custom  │ ...  │
│  └──────────┘ └──────────┘ └──────────┘ └──────────┘      │
└─────────────────────────────────────────────────────────────┘
```

### 核心模块

| 模块 | 说明 |
|------|------|
| `IntegrationManager` | 集成模块管理器，负责插件的加载、初始化和生命周期管理 |
| `DeviceRegistry` | 设备注册表，管理所有设备实例 |
| `StateManager` | 状态管理器，管理所有属性和状态变化 |
| `BusRegistry` | 事件总线注册表，管理发布-订阅事件 |
| `TaskManager` | 任务管理器，提供定时任务和异步执行能力 |
| `I18nRegistry` | 国际化注册表，支持多语言资源管理 |

---

## 快速开始

### 环境要求

- **Java**: JDK 8 或更高版本
- **Maven**: 3.6 或更高版本
- **操作系统**: Linux / Windows / macOS

### 构建项目

```bash
# 克隆仓库
git clone https://github.com/ecat-project/ecat-core.git
cd ecat-core

# 构建
mvn clean package

# 运行
java -jar target/ecat-core-<版本>.jar
```

### IDE 直启调试

生产版本真源是 fat jar manifest 的 `Implementation-Version`。IDE 的普通
`Application` 配置从 `ecat-core/target/classes` 加载，没有 manifest，会在启动期
因版本不可得 fail-fast。

需要保留这种调试方式时，在 IDE 运行配置的 **Program arguments** 中加入：

```text
-dev
```

`-dev` 仅接受 `target/classes` 加载形态，版本动态读取同模块 `pom.xml`，并保留
`requires_core` 版本门执法；生产 jar 启动禁用该形态。

### Maven 依赖

在你的插件项目中添加 ECAT Core 依赖：

```xml
<dependency>
    <groupId>com.ecat</groupId>
    <artifactId>ecat-core</artifactId>
    <version>以公仓最新发布版本为准</version>
    <scope>provided</scope>
</dependency>
```

---

## 进程守护与自升级（4.1.0）

### 两种运行形态

| 形态 | 启动命令 | 守护 |
|------|---------|------|
| 纯 core | `java -jar ecat-core.jar` | 无，与 4.1.0 之前一字不差 |
| supervisor（守护） | `java -jar ecat-core.jar --supervisor` | 有，一个约 16MB 的 supervisor JVM 拉起并看护 core JVM |

jar 是同一个，`--supervisor` 参数决定形态。守护形态下 supervisor 负责：core 崩溃自动重起（退避 1s/5s/15s）、卡死强杀（心跳每 10 秒一行，60 秒没到判卡死）、连续失败三振后停下来等人工（不会无限重启）。

### 怎么以守护形态启动

守护逻辑不依赖任何服务管理器，三种壳的模板都在 `deploy/` 目录：

| 环境 | 壳 | 模板 |
|------|----|------|
| Linux 生产 | systemd | `deploy/ecat-core.service` |
| Windows（Win2003 / Win7+） | NSSM 服务 | `deploy/win2003/nssm-install.bat` |
| 临时后台 | 脚本 | `deploy/start-supervisor.sh` |

core 的 JVM 选项放部署根 `core-java.opts`（每行一个完整选项）：有文件 → supervisor 每轮读取并在日志打一行来源；没有 → core 以 JVM 默认参数启动（日志一行提醒）。经 `ECAT_CORE_JAVA_OPTS_FILE` 显式指定路径而文件不存在或不是普通文件 → supervisor 拒绝启动 core（解析失败按启动失败计数、三振退 0 等人工，不静默裸起）。来源行对带值的选项打码；例外：core 的 JVM 拒绝某个选项时，会把该选项原样回显到同一个日志——带口令的参数写错了会在这里露出，所以选项文件里不要放明文口令。壳的参数要点（`AppExit 0 Exit`、`SuccessExitStatus=143 75` 等）见 [deploy/README.md §7](./deploy/README.md)。

### 怎么升级 core 本体

通过管理台的成组升级发起，前提两个：**core 必须运行在守护形态**（纯 core 形态无人换核）；**平台包（core 本体）必须单独成批**，不与其他集成混批。切换流程：新核 jar 下载校验 → core 退出 → supervisor 翻转「当前 jar」指针 → 起新核并验证 → 成功即完成（新 supervisor 实现随新 jar 下次重启生效）。

### 失败会怎样

- **新核起不来**：supervisor 自动翻回旧核（自动回退，不经人工），旧核收到「上次切换失败」告知后作废该升级计划。
- **切换发起失败**（下载校验不过、切换无法发起）：系统当场自动作废计划，无需人工处理。
- **切换在途时人工回退**：队列页的回退操作会被**显式拒绝**（避免「计划记回退终态而排定重启照常执行」的账实分裂）。
- **计划悬挂**（切换未实际发生，如发起后进程死亡重启）：队列页可**人工作废**该计划，作废后可重新发起升级。

### 需要知道的行为

- **supervisor 退出码**：0 = 有意停止（三振等人工 / core 请求停机），壳不重拉；1 = supervisor 自身故障，壳重拉；75 = 换代让位，壳强制重拉（新实现从新 jar 加载）；143 = SIGTERM 正常停。
- **`ROLLBACK_BLOCKED`**：自动回退连安装件都翻不回去（指针落盘反复失败）时，supervisor 打出该日志行后退出码 0 等人工——绝不带着坏指针静默重启。
- **`.corrupt-*` 留痕文件**：指针文件损坏时，引导层把原文件改名为 `<原文件名>.corrupt-<时间戳>` 后重写指针；该文件由运维按需清理，程序不删。
- **指针文件位置**：默认 `<部署根>/.ecat-data/supervisor-pointer.properties`（记录当前 jar / 上一版 jar / 切换状态），可用 `-Decat.supervisor.pointer=<路径>` 指到别处。**不要手改**——程序自写把非 ASCII 转义成 `\uXXXX`（往返无损，不受影响）；手工编辑遇非 ASCII 须写成 `\uXXXX` 转义（直接写 UTF-8 中文会被读成乱码按损坏处理）。
- **可配项**（系统属性，默认即生产值，非法值启动即报错；均为 supervisor 侧、写在 supervisor 启动命令 `-jar` 之前，例外 `ecat.sidecar.hbIntervalMs` 属 core 侧、守护形态下写进 `core-java.opts`）：

| 属性 | 默认 | 含义 |
|------|------|------|
| `ecat.supervisor.hbStaleMs` | 60000 | 心跳停滞阈值（毫秒），超时判卡死 |
| `ecat.supervisor.bootOkTimeoutMs` | 180000 | 等启动完成的超时 |
| `ecat.supervisor.stopTimeoutMs` | 110000 | 优雅停机等 core 退出的上限 |
| `ecat.supervisor.backoffMs` | 1000,5000,15000 | 崩溃重起退避表 |
| `ecat.supervisor.maxRestarts` | 3 | 三振上限 |
| `ecat.supervisor.stableUptimeMs` | 600000 | 稳定窗：运行满此时长失败数清零 |
| `ecat.supervisor.rollbackRetryBackoffMs` | 1000,5000,15000 | 回退落盘失败的重试退避（恰 3 项） |
| `ecat.sidecar.hbIntervalMs` | 10000 | core 心跳节拍（core 侧） |

完整可配项与排障方法见 [deploy/README.md §7](./deploy/README.md)；守护机制、协议与边界的设计总览见 [Supervisor/README.md](./src/main/java/com/ecat/core/Supervisor/README.md)。

---

## 开发插件

详细的插件开发指南请参考：[**ECAT 集成开发教程**](./doc/tutorial/README.md)

### 开发文档

- [ECAT 集成开发教程](./doc/tutorial/README.md) - 完整的开发文档，包括：
  - 项目结构和核心文件说明
  - 设备开发规范和命名规则
  - I18n 国际化系统详解
  - 单元测试要求
  - Maven 配置规范
  - 常见问题解答

---

## 核心概念

### 设备 (Device)

设备是 ECAT 中数据采集和控制的基本单元。每个设备：

- 继承自 `DeviceBase`
- 拥有唯一的 `id` 和 `name`
- 包含多个属性 (`Attribute`)
- 支持生命周期管理 (`init`, `start`, `stop`, `release`)

### 属性 (Attribute)

属性是设备的数据点，可以是：

| 类型 | 说明 |
|------|------|
| `NumericAttribute` | 数值型属性（温度、压力等） |
| `TextAttribute` | 文本型属性 |
| `BinaryAttribute` | 布尔型属性 |
| `CommandAttribute` | 命令型属性（可执行的操作） |
| `SelectAttribute` | 枚举型属性 |

#### 值模型与不可变状态

每个属性内部持有可变的工程值，对外**只通过**不可变强类型快照暴露：

- **`getState(): AttrState<T>`** —— 当前状态的唯一对外入口。`AttrState<T>` 不可变（全字段 `final`、集合类 value 防御性拷贝），总线订阅者与 API 读到的是字段自洽的快照，无撕裂读。
- **`AttrState<T>`** 承载工程值（`T value`）、`valueType`（`Class<T>` = 属性的 targetType，非枚举）、`status`、业务单位（`nativeUnit`）、派生的 `displayValue`、以及 `Instant` 类型的 `lastUpdated`/`lastChanged`。`getDisplayValue(toUnit)` 是基于已是工程值的 value 做纯单位换算，零 live 属性依赖。
- **线性换算属性**（如 4-20 mA → 工程量）将原始信号保留为内部 `rawValue`（单位 `inputUnit`），不进 state、不持久化。设备经 `updateRawValue(信号)` 灌入原始信号；逻辑设备/API 经 `updateValue(工程值)` 设业务值——两个 public 入口职责分离，语义不同不可混用。
- **原始信号字段为 `protected`**：`value`、`status`、`getValueType()`、`getUpdateTime()` 不在对外面上。跨模块、跨线程消费方一律读 `getState()`——这是项目铁律：总线与 API 不读属性脏数据。
- **持久化围绕 state**：`StateManager.saveState` 经 `PersistedState.from(state)` 序列化当前 `AttrState`；`restore` 据此重建 `lastState`。`rawValue` 不恢复（重启重新采集）。

### 集成 (Integration)

集成是功能模块的载体：

- `IntegrationBase` - 无设备管理的基础类
- `IntegrationDeviceBase` - 带设备管理的基础类

### 事件总线 (Bus)

发布-订阅模式的事件系统，用于模块间通信：

```java
// 发布事件
core.getBusRegistry().publish("my-topic", eventData);

// 订阅事件
core.getBusRegistry().subscribe("my-topic", new EventSubscriber() {
    @Override
    public void onEvent(String topic, Object data) {
        // 处理事件
    }
});
```

---

## 更多资源

- **示例插件**: [ecat-integrations](https://github.com/ecat-integrations)
- **开发文档**: [ECAT Core 开发指南](https://github.com/ecat-project/ecat-core/wiki)
- **问题反馈**: [GitHub Issues](https://github.com/ecat-project/ecat-core/issues)

---

## 协议声明

1. 核心框架：ECAT Core 采用 **Apache License 2.0** 开源协议
2. 插件开发：基于 ECAT Core 开发的插件需遵守 Apache 2.0 协议规则
3. 版权保留：若复用 ECAT Core 代码片段，需保留原版权声明

### 许可证获取

- ECAT Core 完整许可证：[LICENSE](./LICENSE)
- Apache 2.0 协议文本：https://www.apache.org/licenses/LICENSE-2.0

### 致谢

- Home Assistant 提供的设计参考
- Spring Boot 提供的jar机制


