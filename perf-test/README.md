# 性能测试

单一压测工具：**原生 k6 v1.4.0**（`target/tools/k6-v1.4.0-windows-amd64/k6.exe`）。旧 lite/JMeter/accept-bench 已删除（等价性验证见 [round-perf3/09](../docs/rounds/round-perf3/09-压测体系重构与基准重建.md)）。

一条命令跑完一批，每轮自动产出按链路排版的结果卡：

```powershell
pwsh -NoProfile -File loadtest/run-batch.ps1 -Suite regression -Prefix R4   # 回归（合并前/每周）
pwsh -NoProfile -File loadtest/run-batch.ps1 -Suite full -Prefix R4F        # 全量（发布前）
```

| 文件 | 用途 |
|---|---|
| [01-测试计划](01-测试计划.md) | 套件、判定线、停止线、优化对照流程 |
| [02-性能基准](02-性能基准.md) | 当前基准（`baseline.json`）与重建方法 |
| [03-测试参数与数据](03-测试参数与数据.md) | 环境、场景默认参数、数据集、产物 |
| [04-结果展示](04-结果展示.md) | 六段链路结果卡：每个指标是什么、怎么读 |

原则：

- 指标按项目链路组织（压测端→受理→撮合→记账→撤单→资源+正确性），不按工具组织。
- 容量用真开环（constant-arrival-rate）；回归只和同场景基准比。
- 长测试按批统一跑，不为每个小改动单独压测。
- 本机混部（应用+MySQL+k6 同机）；驱动先饱和时查压测端，不改服务端迎合驱动。

边界：脚本在 `loadtest/`，原始结果在 `target/perf/`（不入库），历史决策在 `docs/rounds/`。