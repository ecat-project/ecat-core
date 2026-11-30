# LogicDevice 事件驱动设计（ConfigEntry 事件 → 属性替换）

> 面向维护者的现行机制说明：逻辑设备如何订阅 ConfigEntry 生命周期事件、离线/上线时在真实属性与占位属性之间切换。

设计总结                                                                                                                                    
                                                    
整个方案分为 4 层：                                                                                                                         
                                                                
1. 事件模型层（ecat-core/Bus）— ConfigEntryEvent + BusTopic.CONFIG_ENTRY_LIFECYCLE（SYNC）                                                  
2. 事件发布层（ConfigEntryRegistry）— 5 个 notify 方法后发布事件，标注事件质量等级                                                          
3. 事件监听层（子集成）— 各子集成自行订阅，过滤逻辑设备坐标的事件，按 Action 分发处理                                                       
4. 属性替换层（LogicDevice）— 离线时真实 attr → placeholder，上线时 placeholder → 真实 attr，每次重建反向索引，通过 alarm_status            
聚合发布状态变更

关联注意点：
- 机制采用Config Entry ID作为事件主键，使用DeviceBase.getId()作为设备主键，效果是enable/disable事件能实现reconfigure online 和 offline 的自动恢复。但当用户删除设备后，entryId一定会变化，即使新建设备还能使用旧uniqueID，新的entry device也不会匹配到旧设备的反向索引。

完成结果：
1. ConfigEntryEvent 数据类 — 事件载体，包含 entryId、coordinate、Action
2. BusTopic.CONFIG_ENTRY_LIFECYCLE — 新的主题，采用 SYNC dispatch 模式
3. ConfigEntryRegistry 事件发布 — 在 5 个通知方法之后发布
4. ILogicAttribute.dispose() — 用于资源清理的默认方法
5. LogicDevice attr 替换方法 — replaceAttrWithPlaceholder、replacePlaceholderWithRealAttr、findPlaceholderAttrs
6. LogicdeviceIntegration.findAffectedLogicAttrs() — 通过反向索引直接查找（而非 DeviceRegistry）
7. AirstationIntegration 事件订阅 — 订阅、过滤和事件处理

ConfigEntry Lifecycle Event Bus — 完整调用链                                                                                                




  一、关键类和角色                                                                                                                            
                                                                  
  ┌────────────────────────┬────────────────────────┬─────────────────────────────────────────────────────────────────────────────────┐
  │           类           │          模块          │                                      角色                                       │
  ├────────────────────────┼────────────────────────┼─────────────────────────────────────────────────────────────────────────────────┤
  │ ConfigEntryRegistry    │ ecat-core              │ 事件发布方 — 管理 ConfigEntry 的 CRUD，在 notify 后发布事件                     │
  ├────────────────────────┼────────────────────────┼─────────────────────────────────────────────────────────────────────────────────┤
  │ ConfigEntryEvent       │ ecat-core              │ 事件数据 — 携带 entryId、coordinate、Action                                     │
  ├────────────────────────┼────────────────────────┼─────────────────────────────────────────────────────────────────────────────────┤
  │ BusTopic               │ ecat-core              │ 主题定义 — CONFIG_ENTRY_LIFECYCLE("config.entry.lifecycle"), SYNC 模式          │
  ├────────────────────────┼────────────────────────┼─────────────────────────────────────────────────────────────────────────────────┤
  │ BusRegistry            │ ecat-core              │ 事件总线 — publish → subscriber 分发                                            │
  ├────────────────────────┼────────────────────────┼─────────────────────────────────────────────────────────────────────────────────┤
  │ AirstationIntegration  │ logicdevice-airstation │ 事件订阅方 — 订阅并按 Action 分发处理                                           │
  ├────────────────────────┼────────────────────────┼─────────────────────────────────────────────────────────────────────────────────┤
  │ LogicdeviceIntegration │ logicdevice            │ 公共工具 — 提供 findAffectedLogicAttrs()                                        │
  ├────────────────────────┼────────────────────────┼─────────────────────────────────────────────────────────────────────────────────┤
  │ LogicDeviceRegistry    │ ecat-core              │ 反向索引持有者 — 维护 物理设备ID:attrId → LogicDeviceAttrRef 的映射             │
  ├────────────────────────┼────────────────────────┼─────────────────────────────────────────────────────────────────────────────────┤
  │ LogicDevice            │ ecat-core              │ 属性容器 — 提供 replaceAttrWithPlaceholder() / replacePlaceholderWithRealAttr() │
  ├────────────────────────┼────────────────────────┼─────────────────────────────────────────────────────────────────────────────────┤
  │ LogicDeviceAttrRef     │ ecat-core              │ 反向索引值 — 包含 logicDevice 实例 + logicAttr 实例                             │
  └────────────────────────┴────────────────────────┴─────────────────────────────────────────────────────────────────────────────────┘

  二、核心主键说明

  这是理解整个机制的关键。系统中有 3 种 ID 容易混淆：

  ┌────────────────────┬──────────────────────────────────────┬───────────────────────────────┬───────────────────────────────────────────┐
  │      ID 类型       │                示例值                │             来源              │                   用途                    │
  ├────────────────────┼──────────────────────────────────────┼───────────────────────────────┼───────────────────────────────────────────┤
  │ entryId            │ cdb7c301-f622-4836-885f-7074bfe3188d │ ConfigEntry 创建时生成        │ ConfigEntryRegistry 缓存 key、API         │
  │                    │                                      │                               │ 操作标识                                  │
  ├────────────────────┼──────────────────────────────────────┼───────────────────────────────┼───────────────────────────────────────────┤
  │ uniqueId           │ saimosen_air.monitor.qc_345b657f     │ ConfigEntry.data 业务标识     │ ConfigEntry 业务展示、LogicDevice.getId() │
  │                    │                                      │                               │  返回此值                                 │
  ├────────────────────┼──────────────────────────────────────┼───────────────────────────────┼───────────────────────────────────────────┤
  │ DeviceBase.getId() │ 对于 ConfigFlow 设备 = entryId       │ id == null ?                  │ DeviceRegistry 注册 key、反向索引 key     │
  │                    │                                      │ entry.getEntryId() : id       │ 前缀                                      │
  └────────────────────┴──────────────────────────────────────┴───────────────────────────────┴───────────────────────────────────────────┘

  关键点: 反向索引 key 格式 = DeviceBase.getId() : attrId = entryId : attrId。所以整个事件处理链中，用 entryId 贯穿查找。

  三、DISABLE 调用链（物理设备下线）

  以 POST /core-api/config-flow/entries/disable {"entryId": "cdb7c301..."} 为例：

  用户/API
    │
    ▼
  ① ConfigEntryController.handleDisableEntry()
    │  从 request body 提取 entryId = "cdb7c301..."
    │
    ▼
  ② ConfigEntryService.setEnabled("cdb7c301...", false)
    │
    ▼
  ③ ConfigEntryRegistry.setEnabled("cdb7c301...", false)
    │
    ├── 3a. notifyIntegrationDisable(entry)
    │     └── SaimosenIntegration.disableEntry("cdb7c301...")
    │         └── device.stop() + DeviceRegistry.remove("cdb7c301...")
    │         ⚠️  此时物理设备已从 DeviceRegistry 移除
    │
    ├── 3b. publishConfigEntryEvent(entry, DISABLE)         ← 关键步骤
    │     └── new ConfigEntryEvent("cdb7c301...", "com.ecat:integration-saimosen", DISABLE)
    │     └── BusRegistry.publishSync("config.entry.lifecycle", event)
    │         └── SYNC 模式：阻塞等待所有订阅者处理完
    │
    ▼ ④ BusRegistry 同步分发到所有 subscriber
    │
    ▼
  ⑤ AirstationIntegration.handleEvent()  [EventSubscriber]
    │  确认 eventData instanceof ConfigEntryEvent
    │
    ▼
  ⑥ handleConfigEntryEvent(event)
    │  过滤：event.coordinate.startsWith("com.ecat:integration-logicdevice") → 跳过
    │  分发：action=DISABLE → handlePhyDeviceOffline(event)
    │
    ▼
  ⑦ handlePhyDeviceOffline(event)
    │  主键：event.getEntryId() = "cdb7c301..."
    │
    ├── 7a. logicdeviceIntegration.findAffectedLogicAttrs("cdb7c301...")
    │     │
    │     ▼
    │     LogicdeviceIntegration.findAffectedLogicAttrs(phyEntryId)
    │       └── ldr.findByPhysicalDevice("cdb7c301...")
    │           │
    │           ▼
    │           LogicDeviceRegistry.findByPhysicalDevice("cdb7c301...")
    │             │  遍历 reverseIndex，匹配 key.startsWith("cdb7c301...:")
    │             │  reverseIndex 内容示例:
    │             │    "cdb7c301...:so2"    → [LogicDeviceAttrRef(indoor_pollutant, so2_indoor)]
    │             │    "cdb7c301...:no2"    → [LogicDeviceAttrRef(indoor_pollutant, no2_indoor)]
    │             │    "cdb7c301...:temp1"  → [LogicDeviceAttrRef(security_alarm, temp_alarm_1)]
    │             │    ...
    │             │  返回 51 个 LogicDeviceAttrRef
    │             │
    │             └── return List<LogicDeviceAttrRef>  [51个]
    │
    ├── 7b. 按 logicDevice.getId() 分组
    │     │  结果: {
    │     │    "logicdevice_station.indoor_pollutant" → [so2_indoor, no2_indoor, o3_indoor, ...]
    │     │    "logicdevice_station.security_alarm"   → [water_leak, smoke_1, ...]
    │     │    "logicdevice_station.ups"              → [ups_status, ...]
    │     │    ...  共 9 个 logic device
    │     │  }
    │
    ├── 7c. 对每个 logic device:
    │     │
    │     ├── logicDevice.replaceAttrWithPlaceholder("so2_indoor")
    │     │     ├── existing.dispose()            // 释放旧 attr 内部资源
    │     │     ├── attrMap.remove("so2_indoor")  // 从内存移除
    │     │     ├── getAttrs().remove("so2_indoor")
    │     │     ├── createPlaceholderAttr("so2_indoor", def)  // 创建 standalone ALARM attr
    │     │     ├── attrMap.put("so2_indoor", placeholder)
    │     │     └── setAttribute(placeholder)     // 放入 DeviceBase.attrs
    │     │
    │     ├── ldr.removeReverseIndex("logicdevice_station.indoor_pollutant")
    │     │     └── 清除该逻辑设备相关的所有反向索引条目
    │     │
    │     ├── ldr.buildReverseIndex("logicdevice_station.indoor_pollutant", logicDevice.getAttrMap())
    │     │     └── 重新扫描 attrMap 重建反向索引（placeholder attr 没有绑定，不会被索引）
    │     │
    │     └── triggerAlarmStatusRecalculation(logicDevice)
    │           ├── logicDevice.getStatusAttrValue("alarm_status")  // 扫描发现 ALARM
    │           └── alarm_status.updateBindAttrValue(null)
    │               └── LStationAlarmStatusAttribute 扫描所有 attr 状态
    │                   ├── 发现 placeholder attr status=ALARM
    │                   ├── alarm_status → "报警" + publicState()
    │                   │     └── BusRegistry.publish(DEVICE_DATA_UPDATE)
    │                   │         └── LogicBindConsumer 处理
    │                   │             └── running_status.updateBindAttrValue("报警")
    │                   │                 └── running_status → "报警" + publicState()
    │                   │
    │                   └── 级联完成: alarm=报警 → running=报警
    │
    ▼ ⑧ 返回 ConfigEntryRegistry.setEnabled()
    │     (SYNC 模式下，所有 subscriber 处理完才继续)
    │
    ▼
  ⑨ 返回 API 响应 {"code": 200, "enabled": false}

  四、ENABLE 调用链（物理设备上线恢复）

  用户/API
    │
    ▼
  ① ConfigEntryRegistry.setEnabled("cdb7c301...", true)
    │
    ├── 1a. notifyIntegrationEnable(entry)
    │     └── SaimosenIntegration.enableEntry("cdb7c301...")
    │         └── 创建新 QCDevice → DeviceRegistry.register(新实例)
    │         ⚠️  新设备 getId() = entryId = "cdb7c301..."
    │
    ├── 1b. publishConfigEntryEvent(entry, ENABLE)
    │     └── BusRegistry.publishSync("config.entry.lifecycle", event)
    │
    ▼
  ② AirstationIntegration.handleConfigEntryEvent(event)
    │  action=ENABLE → handlePhyDeviceOnline(event)
    │
    ▼
  ③ handlePhyDeviceOnline(event)
    │  主键：event.getEntryId() = "cdb7c301..."
    │
    ├── 3a. core.getDeviceRegistry().getDeviceByID("cdb7c301...")
    │     └── 找到新创建的 QCDevice 实例  ✓
    │
    ├── 3b. 遍历 ldr.getAllDevices()  (所有逻辑设备)
    │     │
    │     ▼
    │     logicDevice.findPlaceholderAttrs()
    │       │  遍历 attrMap + mappings 配置
    │       │  对每个 isPlaceholder(attr)==true 的 attr:
    │       │    检查 mappings[attrId].device_id 是否非空
    │       │    返回 Map<attrId, device_id>
    │       │    例如: {"so2_indoor": "cdb7c301...", "no2_indoor": "cdb7c301...", ...}
    │       │
    │       ▼
    │     匹配: placeholder.device_id == event.getEntryId()
    │       │  只保留 "cdb7c301..." 匹配的
    │       │
    │       ▼
    │     logicDevice.replacePlaceholderWithRealAttr("so2_indoor", phyDevice)
    │       ├── existing.dispose()  // 清理 placeholder
    │       ├── attrMap.remove / getAttrs().remove
    │       ├── createAttrFromMapping("so2_indoor", phyDevice)
    │       │     └── 通过 LogicMappingManager 找到对应 Mapping
    │       │         └── mapping.getAttr("so2_indoor", phyDevice, logicDevice)
    │       │             └── 创建绑定到新 phyDevice 的真实 LBindSelectAttribute
    │       ├── realAttr.initFromDefinition(def)  // 应用阈值等配置
    │       └── attrMap.put / setAttribute  // 放入
    │
    ├── 3c. ldr.removeReverseIndex + ldr.buildReverseIndex  // 重建
    │
    └── 3d. 不需要手动恢复 alarm
          └── 物理设备数据到达后通过 bus 自动恢复:
              phyDevice.updateValue("12.5")
                → bus → LogicBindConsumer
                  → so2_indoor.updateBindAttrValue("12.5", NORMAL)
                    → alarm_status 扫描: 所有 attr NORMAL → alarm_status="正常"
                      → running_status="正常"

  五、数据主键流转总结

  ConfigEntryEvent 携带:
    entryId    = "cdb7c301-f622-4836-885f-7074bfe3188d"  ← 贯穿全程的主键
    coordinate = "com.ecat:integration-saimosen"
    action     = DISABLE / ENABLE / ...

  Offline 查找链:
    event.entryId → findByPhysicalDevice(entryId) → 匹配 reverseIndex key 前缀 "entryId:"

  Online 查找链:
    event.entryId → DeviceRegistry.getDeviceByID(entryId) → 获取 phyDevice
    event.entryId → findPlaceholderAttrs().device_id 匹配 → 找到 placeholder

  反向索引 key:
    DeviceBase.getId() + ":" + attrAttributeID
    = entryId + ":" + attrId
    例如: "cdb7c301...:so2" → [LogicDeviceAttrRef(logicdevice_station.indoor_pollutant, so2_indoor)]

  六、反向索引的数据结构

  LogicDeviceRegistry.reverseIndex: Map<String, List<LogicDeviceAttrRef>>

  key 格式: "{物理设备ID}:{物理属性ID}"
    物理设备ID = DeviceBase.getId() = entryId (对 ConfigFlow 设备)

  value: List<LogicDeviceAttrRef>
    每个 ref 包含: { logicDevice实例, logicAttr实例 }

  示例:
    "cdb7c301...:so2"  → [ref(indoor_pollutant.so2_indoor), ref(standard_gas.so2.so2_source)]
    "cdb7c301...:no2"  → [ref(indoor_pollutant.no2_indoor)]
    "cdb7c301...:pm25" → [ref(indoor_pollutant.pm25_indoor)]

  这个设计的关键决策是：Offline 不依赖物理设备存在，直接通过 entryId 前缀匹配反向索引。这解决了 notifyIntegrationDisable
  先移除设备、后发布事件的时序问题。
