# Sable 主动加载与父区块光照

本批适配 `neo-voxy-multiversion` 的 `04b9ee11` 加载策略，并参考 `08e30e0c` 的配置刷新、范围裁剪与光照足迹缓存。适用本项目 Minecraft 1.21.1／NeoForge 21.1.244；完整船体深度保护仍是独立待办。

## 默认行为与配置

**Sable 主动加载现在默认关闭，缺少新字段的旧配置也按关闭处理。** 已由玩家、Sable 或其他加载来源保持活跃的结构仍按原显示距离渲染。需要 Voxy 主动恢复远处结构时，在 Sable 设置组开启主动加载。

| 设置 | 默认值 | 范围／作用 |
|---|---|---|
| `sableLodForceLoading` | `false` | 是否主动加载 |
| `sableLodLoadDistanceChunks` | `32` | 8–192 区块，半径，不是直径 |
| `sableLodLoadBudget` | `4` | 1–64，每维度每 tick 的新请求数 |

单人和 LAN 房主使用客户端设置，持久化到 `voxy-client.toml` 与 `voxy-config.json`；JSON 对应键为 `sable_lod_force_loading`、`sable_lod_load_distance_chunks`、`sable_lod_load_budget`。专用服务器使用世界 `serverconfig/voxy-server.toml` 的同名 camelCase 设置，客户端菜单不能改变远端服务器的加载策略。服务器配置事件通过独立快照发布，不依赖 Create 是否安装。

加载半径受客户端显示距离或专用服务器 Sable `sub_level_tracking_range` 限制。显示设置 `sableLodRendering`、`aeronauticsContraptionMaxChunks` 保持独立；关闭主动加载不缩短已经活跃结构的显示距离。

## 调度与所有权

holding 恢复、近处 ticking 票据、远处 FULL 票据共享每维度预算；按类别轮转，重复进入同一 tick 也不能再次花费预算。计划重建保留旧待办的相对顺序，新需求追加到尾部。近远档位切换先申请替代票据，再释放旧票据；申请中途失败时仍保留可能已产生副作用的清理责任。

足迹枚举先裁到玩家半径，避免按整艘巨大结构的包围盒扫描。只把实际获准的票据中心且已达 FULL 的区块报告为 Voxy 加载。原生 FULL 区块不重复申请 holding；Sable 暂时把部分恢复的结构退回 holding 时，通过 UUID 保留仍在范围内的计划。

关闭、离开范围或失去玩家时释放 Voxy 所有权。仍处于原生 FULL 状态的 holding 区块延后撤销其共享 keep-loaded 标志，避免破坏其他加载者；后续 tick 继续检查。释放失败保留对应记录重试，并继续释放其他项。

预算限制的是**新增请求**，不是已加载区块总量、结构总数、内存或每 tick 耗时的硬上限。原版票据传播、结构自身足迹和其他加载者可让实际常驻范围超过设定半径。

## 压力暂停

新请求接入摄取、保存、网络、建面结果与节点队列压力。任一压力超过 75% 暂停，全部低于 50% 且 MSPT 低于上限的 90% 后恢复。客户端沿用 `distantGenMaxMspt`（默认 45 ms）；专用服务器上限为 50 ms。后台生成关闭时仍发布客户端压力快照。

服务端另计区段准备在途数（64 为目标）和更新待办（2048 为目标），不把可驱逐的已完成准备缓存当作阻止恢复的压力。暂停期间仍释放过期票据。

## 光照订阅

父区块 dirty 标记按实际发送给玩家／结构对的足迹登记，不依赖 Voxy 强加载票据。重叠订阅使用引用计数；最后一个订阅离开时清理 dirty。足迹或客户端区块存储环改变时裁剪已发送记录，静止时仅重试尚未加载的区块。玩家离开、结构删除、维度关闭或兼容禁用时清理对应状态。

光照仍沿用最长 300 tick 的错峰刷新周期。本批没有改变 Sable 的网络协议，也不增加光照包字节预算。

## 验证

验证脚本与运行方法见 [实机夹具说明](../scripts/sable-loading-smoke/README.md)。本批证据独立保存在 `build/reports/sable-loading/`；上一批 `upstream-fixes` 清单只描述当时的源码与产物。

CPU 回归覆盖共享预算、同 tick 重入、待办公平性、两种票据交接、压力期间释放、原生 holding 所有权、失败清理、万项计划收敛、客户端／服务端策略隔离、旧配置默认值、订阅重叠／清理及压力滞回。

加载策略批次的普通离线 `build`：380 项中 340 项通过、40 项 GPU 默认跳过。显式 `-PverifyGpu=true` 的完整构建：380 项全部通过，无失败／跳过；实际 GPU 为 RTX 4060 Laptop、OpenGL 4.6、NVIDIA 591.74。语言键与 Mixin 门禁通过；10 个未安装的可选 Mixin 目标按既有规则跳过。两次 JUnit XML、运行状态、日志及源码校验均归档于 `build/reports/sable-loading/`。后续 UDP 修复的构建另见 [修复说明](sable-udp-fix.md)。

真实夹具使用 64 方块铁梁、Sable `COMMAND_FORCED` 和原版 `/forceload` 等价父区块票据，后台生成关闭。先验证无 Voxy 票据时的光照 dirty，再开启加载、关闭加载和删除结构，最后正常保存退出。它验证其他加载来源下的订阅，不代表所有父区块都由 Sable 自己加载。

默认 UDP 的 `game-seventh`、`game-eighth` 均通过 380 tick 的功能断言，请求峰值均为 4；但各有一条 Sable `Received a sub-level movement packet for a non-existent sub-level`，严格日志验收未通过。增加预热和把父区块准备前移后仍复现。当时尚未隔离原因；后续独立对照已在无 Voxy 环境复现 UDP 快照处理早于 TCP 创建包，见 [包顺序调查](sable-udp-ordering.md)。生产默认值仍保留 UDP。

`game-ninth` 仅在夹具中设置 Sable `disable_udp_pipeline=true`。TCP 场景功能与严格日志验收均通过：票据峰值 5，请求峰值 4，自然加载来源的父区块 dirty 为真，关闭后票据归零、结构删除后订阅消失，正常保存及实例关闭，无 ERROR／FATAL。原版启动／加载耗时告警和节点重复请求 WARN 仍有记录，这不是性能基准。

此前 `first` 至 `sixth` 包括夹具目录保护、API 编译、局部／全局坐标以及构造时质心调整导致的失败，日志按原运行编号保留；这些失败发生于正式功能断言之前。

后续 Sable 2.0.5 客户端 UDP 修复已完成；`game-udp-fixed` 在默认 UDP 下通过相同 380 tick 夹具，票据峰值 5、请求峰值 4，自然光照 dirty 为真，关闭／删除清理及正常保存退出通过，日志无 ERROR／FATAL。新的严格日志与构建证据保存在 `build/reports/sable-udp-fix/verification.json`，见 [UDP 修复说明](sable-udp-fix.md)。

真实多人／跨维度 holding 恢复、专用服务器配置热重载、长期移动大船压力、旋转船体及 Iris／Vista 全部视觉组合仍需单独验收；单元回归不能替代这些场景。

修复前的加载策略批次分发包大小为 14,758,371 字节，SHA-256 为 `9cdb134f65399b5c6a06ae040b24b764891cc356fd3dc733980d6f40edb19997`。当时生产 class 与构建输出逐项一致，中英语言资源与源码一致，不包含测试探针。历史清单 `build/reports/sable-loading/verification.json` 仍分别记录 TCP 通过结果与默认 UDP 严格日志失败；它不描述后续加入 UDP 修复的当前 JAR。
