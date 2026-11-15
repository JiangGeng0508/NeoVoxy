# Sable 2.0.5 UDP 快照时序修复

2026-11-15：修复 [独立调查](sable-udp-ordering.md) 中复现的客户端处理顺序问题。UDP 姿态先于 TCP 创建包时，暂存最新姿态，在可靠创建安装初始姿态后补交到 Sable 原生插值器。保留默认 UDP、TCP 回退与现有包格式。

## 实现

兼容层仅在客户端且 Sable 版本恰为 `2.0.5` 时启用六个 Mixin。启动判断不引用可选 Sable 类型，专用服务器不注册这些客户端 Mixin；其他版本不自动套用本次包 ABI。

- 每个 `ClientSubLevelContainer` 独占一个 `SableSnapshotInbox`，最多暂存 256 个未知 plot，每个仅保留最新 tick 的独占 `Pose3d` 副本。容量满时淘汰最早保留的项；2 秒后过期，客户端容器 tick 主动清理。此上限约束未知 plot 暂存，不是活跃结构总数上限。
- TCP 创建包原生处理完毕、初始姿态已安装后，登记创建 tick 下限。暂存快照只有比初始姿态更新才补交；相同或旧 tick 丢弃。
- 活跃 plot 记录最新已接受 tick，UDP 重复／乱序旧快照不再进入插值器。正常新快照直接交付，无暂存副本；整数 tick 比较支持回绕，假定比较间隔小于半个 32 位计数周期。
- TCP 快照仍走原生路径，同时推进 UDP 接受下限。删除清除对应活跃／暂存项，删除后迟到快照不能重新创建结构；它至多短暂占用有界暂存，plot 重用时由较新的创建 tick 排除旧姿态。
- 世界替换／断开时关闭旧容器的 inbox，释放所有记录并拒绝继续接收。UDP 快照和快照信息任务入队时绑定当前连接及世界，执行前复核两者身份；认证包沿用原有处理。

实现入口见 [SableClientSnapshots](../src/main/java/me/cortex/voxy/client/compat/sable/SableClientSnapshots.java)，纯状态机见 [SableSnapshotInbox](../src/main/java/me/cortex/voxy/client/compat/sable/SableSnapshotInbox.java)，Mixin 与版本判断由 [ClientVoxyMixinPlugin](../src/main/java/me/cortex/voxy/client/mixin/ClientVoxyMixinPlugin.java) 注册。

## 真实游戏验证

环境为 Minecraft 1.21.1、NeoForge 21.1.244、Sable 2.0.5、Create 6.0.10、Sodium 0.8.12，使用同一源世界的独立副本。默认关闭 Voxy 主动加载；加载夹具在断言流程中显式开启再关闭。

| 最终代码场景 | 结果 | 日志与生命周期 |
|---|---|---|
| `fixed-faults-2`：默认 UDP，三次结构创建／删除，注入早到、重复、旧 tick 及删除后迟到 | 228 条接收记录、203 次原生插值交付；18 项断言通过，最新早到姿态各补交一次 | 无 ERROR／FATAL；三次初始化／删除与正常保存退出 |
| `fixed-tcp-1`：显式 TCP 回退，同样三次结构生命周期 | 210 条接收记录、210 次原生插值交付，无缺失结构快照 | 无 ERROR／FATAL；正常保存退出 |
| `game-udp-fixed`：原加载／光照夹具，默认 UDP | 380 tick 通过；票据峰值 5、每 tick 请求峰值 4；默认零 Voxy 票据时光照 dirty、启停与订阅清理通过 | 无 ERROR／FATAL；正常保存及实例关闭 |

注入从 Sable 真实公开 UDP handler 进入，原生 `receiveSnapshot` 返回处记录 `applied`。夹具断言较新的早到姿态实际补交一次、被取代的早到姿态不交付、创建后的重复／旧姿态拒绝、新姿态正常交付，以及删除后迟到姿态不复活结构。最终 inbox 活跃／暂存数均为零。接收时结构尚不存在的记录在修复后仍可出现，不能再用这类记录数量等同于 ERROR 数量。

早期 `fixed-natural-1` 的自然 UDP 运行也有 2 条早到快照且无错误；它发生在补齐世界关闭钩子之前，最终验收采用上表的最终代码运行。中间验证日志保留。

## 覆盖边界

8 项状态机单元回归覆盖最新早到姿态、创建初始姿态优先、删除及 plot 重用、TCP 下限、万项输入容量／过期、容器隔离、tick 回绕和旧世界关闭。实机覆盖本地集成服务器的上述创建／移动／删除链与正常退出。

**原生快照包没有维度、会话或结构 UUID。** 已排队的旧世界任务会被身份复核拦截，容器状态也彼此隔离；但在切换后才首次到达的新收包，无法仅凭 plot 和 tick 完整辨认其发送时所属世界。彻底解决这类网络身份歧义需要协议扩展。没有执行真实跨维度切换／断线重连、公网丢包或专用服务器联机实验，不把单元回归和正常退出当作这些场景的验收。

## 复现与证据

普通离线 `build`：388 项中 348 项通过、40 项 GPU 默认跳过。显式 `-PverifyGpu=true` 的完整构建：388 项全部通过，零失败／跳过。实际 GPU 为 RTX 4060 Laptop、OpenGL 4.6、NVIDIA 591.74。语言键检查通过；Mixin 检查通过（100 个注册、110 项目标检查、306 项成员检查，10 个缺席可选目标按规则跳过）。

命令、原始接收／插值序列、断言和构建归档方式见 [探针 README](../scripts/sable-udp-probe/README.md)。当前收集器为 `scripts/sable-udp-probe/verify-fix.py`，输出 `build/reports/sable-udp-fix/verification.json`，包含 CPU／GPU XML 哈希、原始日志哈希、源码与分发包校验。

最终分发包为 `build/libs/voxy-0.2.20-beta+neoforge.jar`，14,773,785 字节，SHA-256 为 `b0ba9ed77a939dfee82f45541dff7ffa44095608fb5fe4e63297dba8c22a9019`。919 个生产 class／资源条目与构建输出逐项一致，中英语言资源与源码一致，包内不存在 Sable 加载／UDP、模型、网络或 GPU 测试探针。

`build/reports/sable-udp/verification.json`、`build/reports/sable-loading/verification.json` 和 `build/reports/upstream-fixes/verification.json` 继续保留原批次快照。它们不描述当前修改后的生产源码或 JAR。
