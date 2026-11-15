# Sable 2.0.5 的创建包与 UDP 快照顺序

2026-11-15 对 [Sable 加载策略验收](sable-loading-policy.md) 中的 `Received a sub-level movement packet for a non-existent sub-level` 做独立对照。

**无 Voxy 环境同样能复现：客户端执行 UDP 快照时，TCP 结构创建包尚未处理。** Voxy 不是该错误的必要条件。下文保留修复前的调查结果；后续已完成 Sable 2.0.5 客户端兼容修复，默认 UDP 严格日志验收通过，见 [修复与验证](sable-udp-fix.md)。

## 方法

新增独立模组 `sable_udp_probe`，每组都使用同一源世界副本、Minecraft 1.21.1、NeoForge 21.1.244、Sable 2.0.5、Create 6.0.10、Sodium 0.8.12。各重复三次 64 方块铁梁的创建、跟踪和删除，保留原生 Sable 强加载与父区块 `/forceload` 等价票据。

无 Voxy 组的 `MOD_CLASSES` 和运行 classpath 均排除生产类／资源目录；实际 ModList 断言 Voxy 缺席。启用 Voxy 组使用上一批同一份生产代码，主动加载仍关闭。第三组只在世界副本设置 Sable `disable_udp_pipeline=true`。

探针在真实包处理函数入口和返回处记录序号、单调时钟、线程、plot、快照 tick、TCP／UDP 和结构是否已存在。记录先保存在内存，结束时写 JSONL。没有更改发包、队列调度或包处理的控制流，也没有过滤错误日志。它观察的是**处理顺序**，不能据此直接推断线上传输延迟。

## 结果

结果表由 `scripts/sable-udp-probe/summarize.py` 根据三组原始记录生成并校验，汇总保存在 `build/reports/sable-udp/verification.json`。

| 场景 | 快照条目 | 处理时结构尚不存在 | 完成初始化／删除 | 严格日志验收 |
|---|---:|---:|---|---|
| 无 Voxy，默认 UDP | 210 | 2 | 三次均完成 | 2 条上述 ERROR |
| 启用 Voxy，默认 UDP | 210 | 3 | 三次均完成 | 3 条上述 ERROR |
| 无 Voxy，TCP | 210 | 0 | 三次均完成 | 无 ERROR／FATAL |

无 Voxy 组第一艘结构的处理顺序为：

1. 序号 0：UDP 快照，插值 tick 138，plot 0，结构不存在。
2. 约 14.5 ms 后，序号 1：进入 TCP `ClientboundStartTrackingSubLevelPacket.handle()`。
3. 序号 2：创建处理返回，结构存在。
4. 序号 4：`ClientboundFinalizeSubLevelPacket` 完成。
5. 序号 5 起：后续 UDP 快照处理时结构存在。

三次初始化和删除，以及后续可用快照均由断言检查。三组需要正常保存退出；错误快照不会在当前样本中造成永久缺失。三次生命周期不足以比较 Voxy 对发生率或时序的影响，也未测专用服务器、公网丢包、跨维度和断线重连。

## 代码链路

核查对象是本机固定的 Sable 2.0.5 JAR，相关 `javap` 输出保存在同一证据目录。

- `SubLevelTrackingSystem.sendFullSync()` 通过 `ClientboundBundlePacket` 发送创建、区块和 finalize；同一 `tick()` 后续调用 `sendMovementUpdates()`。
- 移动快照可通过 `SableUDPServer.sendUDPPacket()` 发出。客户端 `SableUDPChannelHandlerClient.channelRead0()` 将处理任务加入 `SableClient.NETWORK_EVENT_LOOP`。
- Sable 的 `mixin.plot.MinecraftMixin` 在客户端 tick 的 `Tutorial.onLookAt` 注入点排空该独立队列。
- `ClientboundSableSnapshotDualPacket.handleClient()` 立即按 plot 查找结构。缺失时记录 ERROR 并跳过该条；此时尚未处理的 TCP 创建包之后仍可建立结构并提供初始姿态，后续快照正常进入插值状态。

服务器先提交 TCP bundle 并不构成客户端处理 UDP 前已经创建结构的确认。当前双通道间没有这项保证。即使静默丢弃早到快照可以由创建包初始姿态恢复，该 ERROR 仍会使严格日志验收失败。

## 交付与边界

新增 [可复现探针及运行说明](../scripts/sable-udp-probe/README.md)。第一次运行因 Gradle 任务尚未注册而失败；第二次因多目标诊断 Mixin 的 Shadow remap 设置错误而缺失跟踪记录。这两份失败日志保留，正式结论使用修正后的 `control-udp-3`、`voxy-udp-1` 和 `control-tcp-1`。

后续若修复协议，应由 Sable 的创建／删除生命周期负责区分早到与迟到快照，并处理连接、维度和 plot 重用；单纯增加固定延迟不能建立顺序保证。本轮没有修改生产 Java、资源、网络默认值或分发包。校验脚本将当前生产源码与上一批清单逐项比较，并确认 JAR 哈希相同、探针缺席；上一批 380 项完整 GPU 构建证据继续单独保留。

## 2026-11-15 修复进度

后续生产代码已加入按客户端容器隔离的快照暂存及 tick 校验。真实处理链上的 18 项乱序注入断言、TCP 回退，以及此前失败的默认 UDP 加载夹具均通过，日志没有 ERROR／FATAL。原生插值调用另行跟踪，确认较新的早到姿态实际补交。

本文件原三组结果与 `build/reports/sable-udp/verification.json` 保留为修复前证据。当前代码使用 `scripts/sable-udp-probe/verify-fix.py`，新清单写入 `build/reports/sable-udp-fix/verification.json`；原 `summarize.py` 的“生产源码不变”检查已不适用于修复后的工作区。协议本身未增加维度／会话标识，适用范围及剩余边界见 [修复说明](sable-udp-fix.md)。
