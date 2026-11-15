# Sable 加载策略实机夹具

在世界副本中启动 Sable 2.0.5、Create 6.0.10 和 Sodium，建立真实的 64 方块铁梁结构。Sable 原生强加载票据维持结构，原版 `/forceload` 等价票据提供父区块，模拟 Voxy 以外的加载来源。

```powershell
.\gradlew.bat runClient --offline --console=plain -I scripts/sable-loading-smoke.gradle -PsableSmokeId=local-check
```

源世界默认 `.agents/work/verification/server/smoke-world`，可用 `-PsableSmokeWorld=路径` 指定。每次使用新的 `sableSmokeId`；世界副本、配置、源 `level.dat` 哈希、日志和结果保存在 `build/reports/sable-loading/game-<ID>/`。脚本不会覆盖旧夹具目录。

夹具预热 100 tick，先准备父区块，再构造和定位结构。需要检查 TCP 路径时，追加 `-PsableSmokeDisableUdp=true`，仅在本次世界副本中设置 Sable `disable_udp_pipeline=true`。报告会记录该设置，不改变正式默认值。

夹具先验证默认无 Voxy 票据仍能登记父区块光照 dirty，再开启 32 区块／每 tick 4 请求的加载策略，检查多 tick 准入，最后关闭策略、移除结构及原生票据，检查订阅清理并正常保存退出。预算断言读取生产调度器与实际票据集合，光照断言通过真实放置发光方块触发。

**Gradle 退出码为零不等于夹具通过。** 必须存在 `sable-loading-pass.json`，不存在 `sable-loading-failed.txt`，日志包含 `SABLE_LOADING_SMOKE PASS`、所有维度保存完成和实例关闭，且没有 ERROR／FATAL。测试失败会写失败文件并请求正常退出。

探针仅由 init script 加入源码集。运行后执行普通 `build`，并检查分发 JAR 不包含 `SableLoadingSmoke`；不要分发带探针的中间产物。

本批构建分别使用普通 `build` 和 `build -PverifyGpu=true`，将每次 `build/test-results/testJunit/TEST-*.xml`、`testJunit-run.json` 归档为报告目录的 `cpu-xml`／`gpu-xml` 和 `cpu-run.json`／`gpu-run.json`。构建日志保存为 `cpu-build.log`／`gpu-build.log` 后，执行 `python scripts/sable-loading-smoke/verify.py --game <ID>` 校验并生成源码／产物清单。
