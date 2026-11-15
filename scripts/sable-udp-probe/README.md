# Sable 双通道顺序对照

独立测试模组 `sable_udp_probe` 记录真实创建、finalize、移动快照和删除处理顺序。默认从运行 classpath 与模组目录中排除 Voxy 生产输出，实际 ModList 也会断言 Voxy 缺席。探针通过独立 source set 编译，不进入分发 JAR。

## 修复前对照记录

以下是修复前调查的归档命令，保留用于解释历史证据；`summarize.py` 会检查生产源码与当时清单一致，不能用于当前已修复的工作区。每组打开游戏并在 420 个有效服务器 tick 后保存退出：

```powershell
.\gradlew.bat runClient --offline --console=plain -I scripts/sable-udp-probe.gradle -PsableUdpId=control-udp-3 *> build/reports/sable-udp/control-udp-3.log
.\gradlew.bat runClient --offline --console=plain -I scripts/sable-udp-probe.gradle -PsableUdpId=voxy-udp-1 -PsableUdpWithVoxy=true *> build/reports/sable-udp/voxy-udp-1.log
.\gradlew.bat runClient --offline --console=plain -I scripts/sable-udp-probe.gradle -PsableUdpId=control-tcp-1 -PsableUdpDisable=true *> build/reports/sable-udp/control-tcp-1.log
python scripts/sable-udp-probe/summarize.py
```

这些 ID 对应本次归档，已有目录会拒绝覆盖。复跑时更换 ID，汇总时用 `--control-udp <ID> --voxy-udp <ID> --control-tcp <ID>` 指定对应三组。源世界默认 `.agents/work/verification/server/smoke-world`，可用 `-PsableUdpWorld=路径` 指定；执行前创建日志目录 `build/reports/sable-udp`。

每组复制源世界并安装固定的 Sable、Create、Sodium，在 100 tick 预热后准备父区块，然后顺序建立、跟踪、移除三艘铁梁。原生票据由探针在退出前释放。`source-world.json` 记录源 level.dat 哈希、运行 classpath、MOD_CLASSES 与网络选项。

`result.json` 的 `state=passed` 只表示实验断言成立，包括正确的 Voxy 加载状态、三次初始化／删除和后续快照；**不表示严格日志验收通过**。原调查汇总另列 `strictLogPassed` 和全部 ERROR。处理记录在 `packet-trace.jsonl`，没有逐包同步写盘；历史运行没有注入故障。探针失败时写 `failed.txt` 并请求正常退出，因此必须检查结果文件，不能只看 Gradle 退出码。

汇总脚本检查真实 TCP／UDP 模式、错误条数与缺失快照数一致、无其他 ERROR／FATAL、正常保存退出、同一源世界、无 Voxy 组的隔离，以及生产源码／JAR 与上一批校验清单一致。

结论和运行边界见 [调查记录](../../docs/sable-udp-ordering.md)。

## 当前修复验收

当前探针增加 `applied` 记录，直接观察原生插值器接收，启用 Voxy 时读取兼容层 inbox 统计。`-PsableUdpFaults=true` 在真实公开 UDP handler 注入早到新／旧 tick、创建后的重复／过期 tick、新姿态和删除后迟到姿态，每艘结构 6 项断言、三艘共 18 项。故障模式延长到 450 tick，让最终迟到暂存过期。它不模拟公网链路丢包，也没有跨维度／重连流程。

下列 ID 是本次已归档运行。复跑时更换为新 ID，并将同名日志和收集器参数一并更新；运行前确保两个日志父目录存在。使用同一源世界：

```powershell
.\gradlew.bat runClient --offline --console=plain -I scripts/sable-udp-probe.gradle -PsableUdpId=fixed-faults-2 -PsableUdpWithVoxy=true -PsableUdpFaults=true *> build/reports/sable-udp/fixed-faults-2.log
.\gradlew.bat runClient --offline --console=plain -I scripts/sable-udp-probe.gradle -PsableUdpId=fixed-tcp-1 -PsableUdpWithVoxy=true -PsableUdpDisable=true *> build/reports/sable-udp/fixed-tcp-1.log
.\gradlew.bat runClient --offline --console=plain -I scripts/sable-loading-smoke.gradle -PsableSmokeId=udp-fixed *> build/reports/sable-loading/game-udp-fixed.log
```

之后在没有 init script 的普通构建中移除加载探针，并分别归档 CPU／GPU 结果。不要同时运行游戏与构建；每次构建成功后再复制结果，后一次 JUnit 会替换活动输出：

```powershell
New-Item -ItemType Directory -Force build/reports/sable-udp-fix/cpu-xml, build/reports/sable-udp-fix/gpu-xml | Out-Null
.\gradlew.bat build --offline --console=plain *> build/reports/sable-udp-fix/cpu-build.log
Copy-Item build/test-results/testJunit/TEST-*.xml build/reports/sable-udp-fix/cpu-xml
Copy-Item build/test-results/testJunit-run.json build/reports/sable-udp-fix/cpu-run.json
.\gradlew.bat build --offline --console=plain -PverifyGpu=true *> build/reports/sable-udp-fix/gpu-build.log
Copy-Item build/test-results/testJunit/TEST-*.xml build/reports/sable-udp-fix/gpu-xml
Copy-Item build/test-results/testJunit-run.json build/reports/sable-udp-fix/gpu-run.json
python scripts/sable-udp-probe/verify-fix.py --faults fixed-faults-2 --tcp fixed-tcp-1 --loading udp-fixed
```

收集器要求 388 项完整构建（普通构建跳过 40 项 GPU）、8 项 inbox 回归、全部真实插值／故障断言、默认 UDP 加载预算与清理、零 ERROR／FATAL 及正常保存退出。它逐项比较 JAR 与生产 class／资源，排除所有测试探针，并记录当前源码及 JAR 哈希。

输出只写 `build/reports/sable-udp-fix/verification.json`，不会覆盖旧加载策略、上游修复和包顺序调查清单。修复后的“接收时结构尚不存在”是正常暂存输入，收集器不再要求它等于错误条数。当前实现与剩余边界见 [修复说明](../../docs/sable-udp-fix.md)。
