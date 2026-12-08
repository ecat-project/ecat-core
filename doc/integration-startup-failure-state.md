# 集成启动失败的如实落状态与启用自救

> 面向维护者与 API 消费方的**现行机制说明**。读完能回答："某集成启动失败了，状态接口为什么这么显示？怎么救回来？"

---

## 1. 目标与收益

集成在某一轮 boot 启动失败时，系统曾出现两类失真：

1. **状态面谎报运行中**：yml 里 `state` 残留上一轮的 `RUNNING`（或缺省，读侧按 RUNNING 显示），面板/审计/自动化读到「运行中、功能正常运行」，而 registry 里根本没有该集成实例——观测与事实脱节。
2. **自救路径被堵死**：失真的运行态让 `canEnable=false`，产品的启用接口无法对失败件重试；唯一的恢复手段是再重启一次整个系统。

现行机制的目标：**启动失败的集成如实落失败态，且不重启即可通过启用路径重试救回**。收益：状态接口即真相源（`running=false`、message 带失败原因、`canEnable=true`）；运维闭环从「重启系统」缩小到「点一次启用」；失败原因结构化落账（带失败级前缀，load 级与启用失败另带 cause 链根因，整体封顶），最常见的 onStart 失败（库连不上、端口占用、设备不可达）排障不必翻日志。

## 2. 状态迁移

不加新状态，复用既有的 `STOPPED + failureReason` 组合表达「失败停待重试」：

```
boot 某轮启动失败（enabled=true 的登记件）
  ├── 装载/生命周期失败 → boot catch 回滚半加载实例（registry 无残留）
  ├── 闭包隔离 / 扫描区失败 → 坐标不入加载循环（registry 本就无实例）
  ├── 版本门失败 → 在加载循环内、注册之前上抛（registry 无实例，boot catch 的回滚为空操作）
  └── 对账（ALL_LOADED 前，全部装载任务结束后执行一次）
        判据：enabled=true ∧ yml state ∈ 形态谓词 ∧ registry 无实例 ∧ tracker 有六级失败账
        → state=STOPPED，failureReason="type=<失败级>; <结构化明细>"，update 刷新

对账后：updateLoadedIntegrationsState（归属 IntegrationLoader，刀 2 重构后经门面
        loadIntegrations 编排调用）把「enabled ∧ 非RUNNING ∧ registry 有实例 ∧ 非超时件」
        翻回 RUNNING 并清 failureReason（本轮真加载成功的件自愈）

enable 重试（产品启用接口，登记成员语义）
  ├── 成功 → state=RUNNING，清 failureReason（重试成功不留旧账）
  └── 仍失败 → 保持 STOPPED，failureReason=「启用失败: <原因>」落登记
                （状态接口读到最新原因，与启用响应同因同文；enabled 语义不变）
```

两条对账形态（`StartupFailureMigrationKind`）：

| 形态 | yml state 谓词 | enabled 处理 | 语义 |
|---|---|---|---|
| 新装件（`NEWLY_ADDED`） | `PENDING_ADDED` | 置 `false` | 从未成功装载过，失败即停用待查，防下轮 boot 自动重试坏件 |
| 存量件（`PREVIOUSLY_LOADED`） | `RUNNING` / 缺省 / `STOPPED` | 保留 `true` | 用户启用意图不变，下轮 boot 自动重试自愈；上轮已 STOPPED 的重试仍失败时原因刷新为本轮账 |

`PENDING_UPGRADE` / `PENDING_REMOVED` 的重启失败语义不同，不由本对账迁移。

## 3. 失败类型全表

六级失败账（`StartupLoadTracker` 词汇表）全部进对账。各级的实例残留与回滚适用性以启动路径代码为准：

| 失败级（type=） | 点账位置 | 是否留有半加载实例 | 回滚是否适用 |
|---|---|---|---|
| `dep-missing` | 装载序推导的依赖闭包隔离 | 无（坐标从未进入加载循环） | 不需要 |
| `jar-missing` | 启动扫描区（jar 文件不存在，明细带 jarPath） | 无（不入 loadOrder） | 不需要 |
| `scan-fail` | 启动扫描区（入口类扫描失败，明细=扫描异常消息） | 无（不入 loadOrder） | 不需要 |
| `parse-fail` | 启动扫描区（ecat-config.yml 解析失败，明细=解析异常消息） | 无（不入 loadOrder） | 不需要 |
| `requires-core` | 装载入口的版本门（任何注册动作之前上抛） | 无 | boot catch 回滚（对未注册坐标为空操作） |
| `load` | 装载/生命周期中途失败（明细带 cause 链根因） | 失败前已注册的残留 | boot catch 回滚半加载实例（实例+flow）；回滚尽力而为，失败不掩盖原始原因 |

对账以「registry 无实例」为真值判据：实例在场不迁（失败发生在装载后的恢复段、或回滚失败留下残留——谎报 STOPPED 会与在场实例矛盾）。对账缺结构化明细时显式抛异常，不做猜测性迁移。

## 4. 已知限制

- **看门狗超时件状态面维持原值**：`onStart` 被硬超时跳过的集成不回滚（超时的 onStart 可能仍在执行，不与在跑生命周期并发拆卸）；它会带一笔 load 级失败账（超时后抛出、落进 boot catch 记账），但靠「registry 在场」判据不被对账迁移、也不被翻回 RUNNING——yml 保持上一轮值（含上一轮失败原因），直到出现确定性结果（人工启用重试或下轮 boot 真成功）。其中人工启用重试对超时件走「实例已在 → 仅恢复运行」分支：在保留下来的实例上再调一次 `onStart`（首次被超时跳过的 onStart 可能仍在执行）。上一轮失败态的件经超时重试后会显示「已停止+旧原因」，这是显式边界而非缺陷。
- **对账日志行受错误限频滤器约束**：同签名的「本轮启动失败，迁移 STOPPED」日志行可能被 `ErrorRateLimitFilter` 限频吞掉（多件同轮迁移时日志只见一条）；登记文件、状态接口、启动报告三者始终是全的——对外断言只认这三个产出物，不认该日志行。
- **新增待重启件超时后停在锁定态**：yml 为 `PENDING_ADDED` 的件若在启动时超时，会停在「新增待重启」的锁定状态，启用、停用、移除都不可用，只能等下一次重启产生确定性结果。如实但不便操作，属已知限制。
- **超时件的不中断等待**：忽略 interrupt 的 onStart 在超时后继续占用看门狗池槽位直到自然结束（GuardedExecutor 诚实边界，有界隔离）。
- **回滚尽力而为**：`unloadIntegration` 的二级异常吞掉仅记 warn，目的是不让回滚失败掩盖原始失败原因；残留实例由对账的 registry 判据兜住（不迁移、零写盘），不谎报失败态。

## 5. 恢复路径

1. **启用重试（首选，不重启）**：失败态 `canEnable=true`，产品启用接口对登记成员全量加载重试（装载序推导走登记成员语义：坐标已在推导集属合法输入，覆盖并入）。成功→RUNNING 并清原因；仍失败→保持 STOPPED 并把本次原因落登记。
2. **下轮 boot 自动重试**：存量失败件 enabled 保留，重启后自动重新加载；成功由 `updateLoadedIntegrationsState`（IntegrationLoader，下同）翻回 RUNNING。
3. **停用/移除**：失败态 `canDisable=false`（未在运行）；`canRemove` 在没有初始依赖者时为 `true`（有初始依赖者时为 `false`），可直接移除后重新接入。
