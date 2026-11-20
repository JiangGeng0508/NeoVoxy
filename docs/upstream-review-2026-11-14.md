# neo-voxy-multiversion 最近 10 个提交对照

核查日期：2026-11-14。本文记录源码比较和后续建议，不代表改动已移植或运行验收通过。

- 本项目：`master`，`23728011c60d16d5e394461aff7d8bbb6fc59c3e`，`0.2.20-beta+neoforge`。
- 参考仓库：本地 `../neo-voxy-multiversion`，`multiversion`，`84ac197d92627aeeea167702757f14bf84c2f26f`，`0.5.0-beta`；未拉取远端。
- 范围：`git log -10`，即 `605ddc090ad5b483afed5fcc6e0c28e8f519378d..84ac197d`。逐项检查提交范围，重点审读与本项目对应的 Minecraft 1.21.1 根工程；其他发行分支用于区分适用范围。
- 两个仓库开始核查时均无未提交修改。本轮只新增本文，没有移植生产代码、修改参考仓库或运行构建／游戏。

## 逐提交摘要

| 提交（新到旧） | 日期 | 实际内容 | 对本项目的结论 |
|---|---|---|---|
| `84ac197d` 移除扩展区块请求功能 | 11-09 | 从三个发行版本移除 fakesight 的请求视距配置、GUI、语言键和 mixin，共 31 文件、+4/-554。移除的是扩大原版区块请求范围的功能。 | 2026-11-20 复核：此前“本项目没有该功能”的结论有误，本项目当时仍保留完整实现，现已移除；服务端 LoD 同步、V2 视距协商和后台生成继续保留。 |
| `95d8f5f5` 调整 sable 远景渲染 | 11-09 | 新增船体原生深度保护，以及在 Iris 进入半透明阶段后向 Voxy 两张深度纹理补入船体深度；6 文件、+350/-5。 | 值得适配，但必须接入本项目当前渲染上下文和所属 Iris 管线，不能直接使用主视口。 |
| `04b9ee11` Sable 加载策略 | 11-08 | 分离显示距离与主动加载距离；主动加载默认关闭，新增半径与每 tick 请求预算；票据分级交接、holding 恢复及父区块光照订阅计数；9 文件、+360/-72。 | 本项目仍有旧的无独立准入预算路径，优先参考。默认行为变化须明确记录。 |
| `a29f1078` fix | 11-07 | 两个 Sable 深度复制／恢复 shader 去掉两个 D24 深度步长的容差，改为直接比较前后深度。 | 本项目仍保留旧表达式，是范围小、可定向验证的候选修复。 |
| `02315324` update README | 11-07 | 中文名称、兼容表和说明调整；1 文件、+11/-11。 | 没有运行时代码；不能将其“支持”表述当成本项目的验收证据。 |
| `08e30e0c` 0.5.0-beta | 11-07 | 313 文件、+14902/-12594。包含线程／保存／资源异常收尾、材质与流体编码、表层数据迁移、联动缓存和网络发送、重载与剔除优化，以及构建清理。 | 主要参考来源，应拆成小批适配；整提交搬运会覆盖本项目已有的多视口、快照、预算与网络实现。 |
| `50555669` 更新 quad_util.glsl | 10-31 | 仅 Forge 1.20.1：保留 `tintColour`，不再将 `uint(-1)` 转为零。 | 根工程 1.21.1 在参考 HEAD 仍保留原逻辑，不能推断本项目也应改；需要先核对对应光影颜色协议。 |
| `9500e807` Revert “。。。” | 10-31 | 完整撤销下面的 `347ae563`。 | 两次提交净差异为空，保留撤销后的方案。 |
| `347ae563` 。。。 | 10-28 | 仅 Forge 1.20.1：把区块遮罩从已绘制集合改为遍历有网格、处于视距内的区段，并新增 Sodium accessor。 | 已撤销；不应移植。本项目按实际绘制状态交接的逻辑继续保留。 |
| `5d724dc7` 清理工作流 | 10-25 | 删除多份工作流，集中为手动矩阵构建，按版本使用 Java 17/21/25，并上传 `dist/*.jar`；5 文件、+38/-298。 | 可参考入口与产物选择，本项目只需 Java 21 单版本任务；不必复制矩阵或取消自动验证。 |

撤销关系已用 `git diff 347ae563^ 9500e807` 核对，输出为空。

## 优先参考：正确性与退出可靠性

### 1. 工作线程计数和异常清理

来源：`08e30e0c` 的 `PerThreadContextExecutor`、`Service`、`ServiceManager`、`WeakConcurrentCleanableHashMap` 和新增 `ExceptionCleanup`。

本项目 [PerThreadContextExecutor](../src/main/java/me/cortex/voxy/common/thread/PerThreadContextExecutor.java) 的 `currentRunning` 自增后，context factory 位于保护范围外；任务抛 `Error` 或异常处理器继续抛错时，也不会执行末尾自减。`shutdown()` 会等待该计数归零。另一个缺口在 [ServiceManager](../src/main/java/me/cortex/voxy/common/thread/ServiceManager.java)：只有 `runJob()` 正常返回成功才扣除全局任务数，异常退出可能留下已经消费的任务计数。

参考实现把运行计数和任务许可结算放入 `finally`，以短暂停等待替代持续自旋；逐项执行清理并将后续异常附加到首个异常。这是代码路径上可确认的异常收尾缺口，尚未在本轮复现实际退出卡住。

适配时保留本项目的小整数加权轮转、`TaskTiming`、队列时间戳和 `Service.running` 同步协议，成对修改任务结算位置，避免重复扣数。验证工厂失败、任务 `Error`、异常处理器失败、清理失败后其他资源仍释放，以及中断后的线程退出。

### 2. GPU 几何清理索引

来源：`08e30e0c` 的 [sort_visibility.comp](../../neo-voxy-multiversion/src/main/resources/assets/voxy/shaders/lod/hierarchical/cleaner/sort_visibility.comp)。

本项目 [同名 shader](../src/main/resources/assets/voxy/shaders/lod/hierarchical/cleaner/sort_visibility.comp) 仍有三处旧路径：取 `visibility[id]` 前未屏蔽最高标志位、局部插入返回 `uint(-1)` 后仍继续迭代、工作组尾部没有 `id >= visibility.length()` 检查。初始化明确会把最高位置 1，因此标志值作为数组下标的问题值得优先修复。

参考改动可作为小补丁，但应新增真实 GPU 回归，覆盖带标志索引、重复插入终止、非整工作组数量和空／无效节点；现有地形解码 GPU 测试不能自动代表清理排序已经覆盖。保留本项目节点回读预留和通知合并机制。

### 3. Sable 深度：小修复与完整保护分开处理

`a29f1078` 修改的 [depth_copy_changed.frag](../src/main/resources/assets/voxy/shaders/post/depth_copy_changed.frag) 与 [depth_restore_unchanged.frag](../src/main/resources/assets/voxy/shaders/post/depth_restore_unchanged.frag) 在本项目仍使用 `2 / (2^24 - 1)` 容差。若新深度仅更近一两个 D24 单位，旧条件可能将真实写入判为未改变。这两个 shader 由 `VoxySableDepthShim` 实际使用。

先验证这个小修复：完全相同、略近、略远、天空、近景遮挡、远处倾斜船体，以及实际深度格式。不要把它与普通 Vista 水面 Alpha 修复混为一项。

`95d8f5f5` 则解决两个更大的交接问题：地形渐变阶段保留船体范围内已有原生深度；船体在 LoD 之后画出时，在 Iris 的 `copyPreTranslucentDepth()` 之后补写 Voxy 不透明／半透明深度纹理。可参考之处包括 double 中先减去相机大坐标、船体局部包围盒测试、scissor 限定、按纹理对象识别重建、独立 sampler，以及 GL 状态恢复。

参考入口直接用 `renderer.getViewport()`；本项目 [VoxyRenderSystem](../src/main/java/me/cortex/voxy/client/core/VoxyRenderSystem.java) 已有 `WorldRenderContext`、`getActiveViewport()` 和按 Iris 实例隔离的副管线。需要明确支持主画面还是当前副画面，不能让 Vista 使用主相机矩阵或给错误的深度纹理补写。还应按本项目实际 Sable/Iris JAR 校验 mixin 位置，测试旋转船体、重叠船体、玻璃、水面、同尺寸不同取景器、重载和失败降级。

### 4. 保存失败的重试与引用所有权

来源：`08e30e0c` 的 `SectionSavingService`，以及 `WorldEngine`／`ActiveSectionTracker` 的保存重试配合。

参考实现覆盖批次创建、添加、提交和关闭失败；先明确引用归属，再进入可能部分执行后抛错的存储操作；失败重标脏并重新安排保存，加入重试间隔。退出重试持续失败时保留未保存数据与存储，报告失败，而非继续声称正常关闭。

本项目 [SectionSavingService](../src/main/java/me/cortex/voxy/common/world/service/SectionSavingService.java) 已有 64 区段／4 MiB／4 ms 的工作单元预算和提交失败重标脏，但没有同等完整的失败退避和收尾协议。可借鉴异常覆盖；不能整类替换丢掉 4 ms 预算，也不能只复制“5 秒后抛错”而遗漏上层关闭顺序。

验证短暂写失败后恢复、长期失败、`add` 部分执行后抛错、`close` 抛错、并发再次变脏和退出时仍持有区段引用。此项与已有 `ClosedChannelException` 记录是不同问题，不能声称因此解决了连接关闭竞态。

### 5. GPU 资源构造失败收尾

来源：`08e30e0c` 的 `Shader`、管线类、`MDICSectionRenderer`、`ModelBakerySubsystem`、`VoxyRenderSystem` 和 `ExceptionCleanup`。

参考方案把字段初始化阶段的 GPU 分配移入可清理的构造范围，覆盖 `RuntimeException | Error`，任一资源释放失败仍继续清理其他项。成功编译程序但 wrapper 构造失败，也删除该 program。

本项目 [Shader](../src/main/java/me/cortex/voxy/client/core/gl/shader/Shader.java) 已在 Vista 工作中补了编译／链接失败释放，不能再列成完全未实现；剩余值得借鉴的是 wrapper 构造失败、`Error`、更高层部分初始化和聚合清理。共享几何由本项目原所有者释放，避免各副管线重复释放。应通过中途失败注入验证对象计数、世界引用和 GL 绑定恢复。

## 优先参考：限制加载与主线程工作

### 6. Sable 显示距离与主动加载解耦

来源：`04b9ee11`。参考 [SableContraptionRenderDistance](../../neo-voxy-multiversion/src/main/java/me/cortex/voxy/commonImpl/compat/sable/SableContraptionRenderDistance.java) 新增 `LoadPolicy`：主动加载默认关闭，默认加载半径 32 区块（配置范围 8–192），默认每 tick 每维度最多 4 个新请求（1–64），最终半径仍受显示／跟踪范围限制。

[SableLodChunkManager](../../neo-voxy-multiversion/src/main/java/me/cortex/voxy/commonImpl/compat/sable/SableLodChunkManager.java) 将 ticking、full、holding 请求轮转准入；旧票据等替代级别获准后才移除，保存尚未完全恢复的结构计划。`SableParentChunkLightSync` 以玩家／结构发送足迹的订阅计数跟踪光照更新，使自然加载的船体也能更新，不依赖 Voxy 自己持有的票据。

本项目 [加载管理器](../src/main/java/me/cortex/voxy/commonImpl/compat/sable/SableLodChunkManager.java) 仍按显示距离计算目标，并在循环里一次申请全部缺失票据和 holding 请求。适合借鉴独立预算与票据交接，并和本项目后台生成压力联动。这个预算只限制新增请求，不是总驻留船体、物理模拟或内存的硬上限。是否沿用上游默认关闭应作为明确的产品行为决定，写入更新说明。

### 7. 辅助表异步读取必须连同 RocksDB 锁范围一起改

来源：`08e30e0c` 新增 [AuxiliaryTableLoader](../../neo-voxy-multiversion/src/main/java/me/cortex/voxy/client/compat/AuxiliaryTableLoader.java)，接入 Copycat、Domum、LittleTiles。

后台读取／解码，前台限量安装；世界引用覆盖读取，实时更新／删除优先于旧扫描结果。参考队列限制为 128 行和 8 MiB 估算载荷，但允许单个合法大条目独占队列，另有 `updatedKeys` 集合，因此不能称为整个链路 8 MiB 硬上限。

本项目 Copycat／Domum 的 `bindWorld()` 仍同步 `forEachAux()`，LittleTiles 的绑定扫描也可一起检查。关键依赖是本项目 [RocksDBStorageBackend](../src/main/java/me/cortex/voxy/common/config/storage/rocksdb/RocksDBStorageBackend.java) 的 `forEachAux()` 在整个 consumer 回调期间持锁。若仅移植会等待前台释放队列的 loader，而前台此时等待同步 aux 读写，就可能互相等待。

参考后端在锁内取得 key/value、锁外调用 consumer，并单独登记／关闭 native iterator。必须共同设计关闭与取消规则，同时适配本项目 RocksDB 生命周期回归。验证满队列时的实时写入、世界关闭、删除覆盖扫描、解码失败重试和超大单行。

### 8. 缓存专用获取与光照预热

来源：`08e30e0c` 的 `ActiveSectionTracker` 和 `DistantLightSampler`。

本项目 [acquireIfCached](../src/main/java/me/cortex/voxy/common/world/ActiveSectionTracker.java) 是先检查 secondary cache，再调用通用 `acquire()`；两步之间条目被逐出时可能回落到存储读取。`acquireIfCachedLocal()` 仅约束为本地存储，并不消除冷读。参考实现改为锁内原子取回／发布，失败直接返回空；加载等待由自旋改为成功／失败通知。

本项目已有跨维度共享、按字节预算的 `SecondarySectionCache`，还已有冷读取失败的 holder 清理，不能复制参考仓库旧的独立 LRU。应把“原子缓存晋升”和等待者身份复核适配到现有共享缓存。

参考 [DistantLightSampler](../../neo-voxy-multiversion/src/main/java/me/cortex/voxy/client/compat/create/DistantLightSampler.java) 以 `(WorldEngine, sectionKey)` 去重，最多 128 个预热 key，细层加载后通知刷新；本项目仍使用只有 section key 的静态集合和无界执行器队列。这里可减少跨世界误去重与积压；其单次烘焙 `Batch` 引用复用也可参考，但包含冷读的批处理应放在允许后台读取的位置。验证跨维度同坐标、缓存晋升时驱逐、关闭期间预热和粗光照被细光照替换。

### 9. 列车／远景实体发送背压与版本失效

来源：`08e30e0c` 的 `CreateTrainSampler`、`DistantTrainSendQueue`、`DistantTrainEncodingBudget`、`DistantTrainPackets`、`DistantContraptionSendQueue`，以及 `FarEntity*`。

参考新增连接身份隔离、形状 revision、缓存失效、最新姿态合并、写入回调成功后才确认，以及受限发送和大包分片。列车队列每轮 16 包／1 MiB，分片 64 KiB；单传输上限 64 MiB，共享编码预算 4 倍传输上限。实际 socket 可写性和仍在途字节也参与准入。分片通道按连接能力选择，旧端大包兼容边界需要专门测试。

本项目 [CreateTrainSampler](../src/main/java/me/cortex/voxy/commonImpl/compat/create/CreateTrainSampler.java) 仍先把 shape ID 加入 `sentShapes` 再直接发送，没有对应的发送结果确认／形状 revision 体系。本项目虽已完成地形 LoD 网络预算，但那不等于列车、载具与远景玩家同步也已受同一预算保护。

建议先补形状变更失效、连接代次和发送确认，再引入分片／编码预算。将这些通道与现有地形预算的总成本一起评估，不能把每连接或每轮限制写成全服务器统一限制；也不要直接沿用 256 MiB 的编码预算。测试慢连接、写失败后的最终静止姿态、新旧端混合、断线重连、车厢方块变化、资源重载和超大形状。网络分片不能解决本项目超过 16 MiB 的模型捕获限制。

## 可按场景引入的优化与联动修复

### 10. 空间遍历、剔除、轨道和动力机械重载

`08e30e0c` 的 [NearbyBuckets](../../neo-voxy-multiversion/src/main/java/me/cortex/voxy/client/compat/NearbyBuckets.java) 在“查询格子”与“已有桶”之间择少遍历，并排序保持既有遍历顺序。本项目 LittleTiles 已有空间桶，但仍逐个访问视距内所有格子；极大视距、稀疏数据场景可受益。保留删除、视距变化和候选缓存失效规则，测量扫描量与分配量。

`DistantVisibility` 用变换后的中心与半长计算 AABB，减少八角点和临时向量；float 边界向外取整。适用于仿射变换，验证旋转、缩放、远坐标及边缘可见性。列车按车体和转向架分别剔除，仅在有可见几何时设置绘制状态和采样光照，也值得参考。

轨道新建 `BakeTask`，每 tick 最多两次网格尝试，完整替代准备好前保留旧模型，带世界／资源代次复核。动力机械新增更新事件去重、扫描游标、失败输入退避与 [KineticAtlasUvs](../../neo-voxy-multiversion/src/main/java/me/cortex/voxy/client/compat/create/KineticAtlasUvs.java)，保留 sprite 身份以便 atlas 重载后重映射卸载模型的 UV。

这些内容可补本项目轨道同步路径和完整热重载验收，但应接入已有 `CreateMeshQueue`，保留其共享 2 ms／2 MiB 预算、旧网格交接和独占快照。每 tick 两次尝试同样不是硬时间上限，也没有提供超大单形状分块捕获的现成解法。

### 11. 材质快照清理与稳定变体键

`08e30e0c` 的 Copycat／LittleTiles 恢复流程会逐个核对历史材料／holder 所在位置是否仍为对应方块，清理删除后的残留记录；不能只看 `maybeHas()`，因为调色板可能保留已删除状态。本项目无来源区块时仍有直接恢复历史记录的路径，摄取层的“整个区段是否仍含兼容方块”判断不能替代逐坐标筛选。

新增 `NbtVariantKey` 对复合标签键排序、保留列表顺序与标签类型。当前本项目 Domum 已有类似规范化实现，FramedBlocks 仍用 `digest(updateTag.toString())`；可以提取共用实现。Copycat 的弱键缓存和稳定主材质选择也可借鉴。要验证同内容不同键顺序、不同数值类型、删除后重载，并保留已有 mapper 变体记录，避免破坏旧 ID。

### 12. 顶点颜色、动画透明度与流体调色板

`08e30e0c` 的 `ReuseVertexConsumer` 区分 packed ARGB API 与内部 ABGR，保留零 Alpha，透明判定检查动画实际使用的各帧；`SoftwareRasterizer` 在顶点颜色不一致时按重心插值。本项目仍使用四边形首顶点颜色，相关输入转换也保留旧写法。应把数据来源和消费者配套核对，测试红蓝不对称、零 Alpha、四色 quad 和非零起始动画帧。

流体改动是另一组配套协议：参考 `BiomeBlendPalette` 把固体混色放在 0–8191、流体混色放在 8192–8703、普通颜色表从 8704 开始并允许扩容；流体使用独立的 9 位颜色索引，保留四个形状位。本项目 [RenderDataFactory](../src/main/java/me/cortex/voxy/client/core/rendering/building/RenderDataFactory.java) 与 `quad_format.glsl` 仍采用旧的颜色／流体位复用方式。

这组值得用于有形状水面与群系颜色的专项，但不能只换 shader 中的常量或移除 `quadUsesBlendPalette()` 判断。需要一并适配 CPU 编码、32/64 位解码、调色板上传和缓冲扩容，验证流体角点、底部高度、调色板耗尽与重载；保留本项目 Vista Alpha 输出和多视口 uniform 协议。

## 暂不直接移植：原始表层存储与迁移

`08e30e0c` 新增 `SurfaceDataCoverage`、`SurfaceDataCodec`、`SurfaceMigrationService`、`SurfaceWorldView` 和 `SurfaceVoxelResolver`，把原始 mip 数据与建面时派生表层区分开，避免派生表层再次向下传播。旧粗层按需从 L0 迁移，缺源保留旧显示；队列最多 64 项，每次处理一个 L0 后让出，有进度标记和重试间隔。这些“原始数据／派生视图分离、可恢复迁移”的设计可学习。

但存在两项明确冲突：

1. **持久化字节冲突。** 参考 [SurfaceDataCodec](../../neo-voxy-multiversion/src/main/java/me/cortex/voxy/common/world/SurfaceDataCodec.java) 在 metadata bits 24–31 写 `0xA1/0xA2`，可能追加 coverage bitmap。本项目 [SaveLoadSystem3](../src/main/java/me/cortex/voxy/common/world/SaveLoadSystem3.java) 已在同一字节写 Xaero known-octants，并用高 32 位 `VOXY` 标记。直接搬运会误读格式或丢失覆盖信息，连带影响 Xaero 未知空气和网络序列化。
2. **快照语义冲突。** 参考 `SurfaceWorldView.sectionData()` 在旧格式 dense 数据无需解析时直接复用 `_rawOrNull()`；本项目刚实现 worker 私有区段快照。不能用该捷径重新引入建面期间读取共享可变数组。

当前 roadmap 明确保持存储格式不变，因此本轮后续优先借鉴渲染时派生的思路。若正式采用新格式，需要单独设计与 Xaero 共存的格式、旧缓存读取／回滚边界、远端映射和覆盖语义、并发迁移及私有快照，再处理季节积雪与地表高度；不是一个 shader 小补丁。

## 本项目已有能力及继续保留的边界

- 本项目 `GPUTiming` 已在提交 GPU 查询时记录 frame、主／副视口和 capture/profile 会话，且有队列上限；参考本轮只补采样持有计数、返回样本计数等，不能覆盖本项目的完整采样模型。
- 本项目已有模型依赖唤醒、加权调度、共享 secondary 字节预算、摄取合并、建面结果预留、节点回读准入和 V1/V2 地形同步。参考的资源清理改动应适配这些所有权关系。
- Vista 原生 Iris 副管线、普通水面合成、上下文隔离和最新 Alpha 修复继续保留。Sable 保护不能绕过这些接口。
- 参考 `UploadStream` 仍有满载 `glFinish()`，SSAO 仍全屏 `glDispatchCompute((width+7)/8, (height+7)/8, 1)`；没有找到与本项目 Xaero 批量提取对应的实现。第四批优化不能因为此次比较就标为完成。
- 普通摄取可恢复硬预算、节点内部集合预算、超大 Create 分块捕获、同场景性能基线和实际游戏验收仍是原有待办。
- `08e30e0c` 删除了旧 `verification` source set、多项验证任务和 mixin 检查脚本；本项目已有更完整的 JUnit、GPU、语言键与 mixin 门禁，全部保留。构建“清理”不能成为删掉回归的理由。
- 参考根工程配置 NeoForge `21.1.217`，本项目为 `21.1.244`；参考 README 的 Sable／Aeronautics 组合也不同于本项目已记录的实测组合。可编译与实际联动验证分开记录。

## 建议的后续顺序

1. **先补小范围正确性回归与修复：** 线程异常计数、GPU cleaner 索引、Sable 两个深度比较；按模块独立提交，不合并成一次大改。
2. **完成当前版本验收并补加载边界：** Vista 最新修复的 GPU／游戏验收、Sable 加载政策与光照订阅；深度保护以当前上下文为基础适配。
3. **推进资源与联动工作：** 保存失败恢复、辅助表异步读取及 RocksDB 配套、缓存原子晋升／光照预热、列车发送与形状版本；按风险分别定向回归。
4. **继续原第三／四批：** 普通摄取硬预算、超大模型分块、内部节点预算；参考轨道分帧、空间桶和资源重载，再实现非阻塞上传、SSAO 活跃瓦片和 Xaero 批量提取。
5. **另立专题：** 流体颜色／形状编码，尤其是涉及格式的表层数据迁移。性能收益仍通过相同世界、路线、分辨率和重复采样测量，不以源码变化量或参考 README 推断。

后续实施时可复用现有 `ServiceManagerTest`、`SectionSavingServiceTest`、`SecondarySectionCacheTest`、`TerrainLodGpuTest`、`SecondaryViewportDepthGpuTest` 和联动生命周期测试；本轮没有执行这些测试，新增路径需要补足对应断言。

2026-11-15 后续进度：线程异常计数、GPU cleaner 索引、Sable 两处深度比较及顶层节点分批处理已完成本批验收；标准／完整 GPU 构建、Sodium／Iris 模型夹具、V1／V2 双客户端压力测试通过，结果见 [修复与验证记录](upstream-fixes-2026-11-15.md)。本报告其余候选项仍按上面的边界保留待办。

2026-11-15 第二项进度：Sable 加载策略、配置桥接、共享请求预算、背压和父区块光照订阅已实现，默认主动加载关闭（包括缺字段的旧配置），开启后默认 32 区块／每 tick 每维度 4 请求。当时真实 TCP 夹具通过，默认 UDP 出现结构移动包顺序错误；后续已修复并通过默认 UDP 完整日志验收，见下文。范围、证据与待办见 [Sable 加载说明](sable-loading-policy.md)，完整船体深度保护另行适配。

UDP 错误的后续调查已完成独立对照：无 Voxy 环境同样复现 UDP 快照处理先于 TCP 创建包，TCP 对照没有该错误；三组结构均完成初始化、后续快照、删除和正常保存退出。这一调查批次只定位原生双通道竞态，不能据三次生命周期比较发生率。复现脚本、包处理序列与证据见 [Sable UDP 调查](sable-udp-ordering.md)。

随后完成 Sable 2.0.5 客户端兼容修复：有界暂存最新早到快照、创建 tick 下限、旧 UDP 拒绝、删除／世界卸载清理和已排队任务的连接／世界复核。18 项真实注入断言、TCP 回退与原默认 UDP 加载夹具均通过，无 ERROR／FATAL。原调查清单保留，新证据与协议身份边界见 [UDP 修复记录](sable-udp-fix.md)。
