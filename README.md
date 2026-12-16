# paper-trade 股票模拟交易系统

模拟 A 股交易规则的证券交易后端演示系统：全链路虚拟资金 + 模拟行情，不对接真实交易与支付。项目按「单库基础业务 → 中间件接入 → 高性能撮合 → 分片高可用」演进，重点展示金融级数据一致性、内存撮合、异步记账与单机性能优化能力。

> **当前进度（2026-12-16）**：第一轮（单库基础业务）、第二轮（Redis / RocketMQ 中间件）与三轮性能专项（round-perf、round-perf2、round-perf3）均已完成并归档；round-perf3 G5 判定受理端 group commit 为负优化并回退，同时确认本机压测驱动为主要瓶颈，**停止服务端性能优化**。第三轮（分库分表与主从）、第四轮（完整清算与指标验证）尚未开始。
> 撮合仅保留 **striped** 单写者实现；记账统一走 RocketMQ 统一 DEAL 消息，记账微批为默认标准开关（`stocksim.booking.batch.enabled=true`）。历史 legacy/sync 链路与受理端 H2 group commit 代码/开关已全量删除；受理 1000 TPS 目标未达成，冻结基线为单实例 **≥380 TPS**。详见 [06-开发路线图](docs/design/06-开发路线图.md) 与 [08-G5受理组批验收与优化终止决策](docs/rounds/round-perf3/08-G5受理组批验收与优化终止决策.md)。

## 当前进度

| 阶段 | 内容 | 状态 |
|------|------|------|
| 第一轮 round1 | 单库基础业务：用户/资金/持仓/订单/内存撮合/最小日切 | 已完成，A1–A18 通过（2026-11-13） |
| 第二轮 round2 | Redis 缓存/布隆/锁/限流、RocketMQ 异步记账、用户撤单、操作审计 | 已完成，B1–B16 通过（2026-11-17）；16 项审查问题已全部整改 |
| 性能专项 round-perf | striped 单写者撮合、DealJournal 组提交、fail-stop 恢复、kill -9 矩阵 | M0–M5 通过；M6 压测冻结线未达成，当时默认未切换（后续 2026-12-09 已切 striped） |
| 性能专项二轮 round-perf2 | 记账去 CAS、双侧合并事务、条带本地锁、权威行情缓存、受理前置查删除、MySQL 容器对比 | N1–N4 通过；冻结 380 TPS / 122.87 成交/s / 98.30 成交/s 三条线；2026-12-09 默认引擎切 striped |
| 性能专项三轮 round-perf3 | 批量开放订单锁、账户成交合并、缓存与查询减量、记账微批（16/2ms）与补偿 | G1/G2/G3 通过并收口；G3 统一诊断 A1+A2+B 全开 S3 窗口成交 **197.58 成交/s（+22.4%）**、booking P99 581 ms、热点下单 P99 不升反降，480 单测 + 25 门控 IT + 三组压测对账全 0；400 线程过载，瓶颈为 COMMIT/fsync 延迟与混部（JMeter 同机）CPU；A1/A2/B 已在标准配置启用；**2026-12-14 H 批收口**：H0 轻量驱动等价性硬门槛未通过（下单 p99 偏差超 ±20%），回退方案 C 以 JMeter 混部口径完成 G4（S3 200/400、S2 定速、受理基准）；D0 业务峰值未确认，受理端 group commit（H2）与行锁未触发 H3，**不发布绝对上限**；**G5 验收否决 H2 并回退开关**（lite S3 成交 -32.7%、受理 SINGLE -57.9%、JMeter 下单 p99 ×2.53），定位真正瓶颈在本机压测驱动，停止服务端优化。详见 [07-G4定标与驱动等价性结论](docs/rounds/round-perf3/07-G4定标与驱动等价性结论.md)、[08-G5受理组批验收与优化终止决策](docs/rounds/round-perf3/08-G5受理组批验收与优化终止决策.md) |
| 第三轮 round3 | ShardingSphere 分库分表、读写分离、一主一从 | 未开始 |
| 第四轮 round4 | 日终批量清算、三方对账、JMeter 指标验证 | 未开始 |

## 已实现能力

MySQL 8 权威存储 + JVM 内存撮合 + Redis 缓存/锁/限流 + RocketMQ 异步记账，另附 Vue 3 前端。九大业务模块 + common 底座：

| 模块 | 能力 |
|------|------|
| auth / user | 注册自动开户、JWT 登录（secret 缺失/默认值/不足 32 字节启动 fail-fast）、管理端角色拦截、用户资料维护 |
| account | 入金/出金（requestId 幂等）、冻结/解冻、资金流水、余额与总资产查询、账户级并发控制 |
| position | 持仓与实时市值、内部增减仓/冻结解冻、T+1 可卖校验（按归属交易日隔离）、持仓流水 |
| order | 下单校验链（涨跌停/整手/零股/停牌/资金/持仓/T+1）、冻结与流水同事务、requestId 幂等（`uk_request_id` 唯一键兜底，热路径无前置 SELECT）、批量下单（`POST /api/orders/batch`，单事务逐笔返回）、订单状态机、用户主动撤单、未成交订单查询（`GET /api/orders/open?limit=50`）、order_status_log 全场景落日志 |
| match | 内存盘口撮合（价格优先/时间优先、对手价成交、部分成交比例解冻、停牌停撮、自成交防护）、成交流水、deal_seq 全局单调、重启盘口重建；**striped** 单写者引擎（条带单写者 + 命令队列 + DealJournal 组提交 + fail-stop/resume） |
| mq | Journal 提交后每笔一条统一 DEAL 消息（默认 hashKey=stockCode，可配置 `stocksim.mq.deal-hash-key=dealNo`），单消费者记账微批落库（`stocksim.booking.batch.enabled=true` 为标准开关；关闭时回退逐成交 `bookBoth()`）；幂等前置、确定性失败识别、任务表补偿（扫全量待记账 + 历史回填）与人工补记 |
| settlement | 最小日切三步（过期撤单解冻 → 行情日切 → today_buy 按归属日清零）、settlement_batch 批次驱动（trade_date 唯一 + settle_step 断点续做）、清算选主锁、运行时对账（资金/持仓/订单口径，差异写 reconcile_diff 并告警） |
| stock | 股票管理、行情查询与随机游走刷新、停牌/复牌/退市、Redis 短 TTL 行情缓存 + 股票长 TTL 缓存 + 布隆过滤器（故障读降级与自动重建）、进程内权威行情缓存（失效推送，miss 回源 DB） |
| common | 统一返回与错误码、雪花 ID、交易日历、金额精度、traceId 链路、全局异常、操作审计、接口限流、可观测指标与 SLO、告警外发、本地条带锁/Redisson 锁可切换 |
| web | Vue 3 + TypeScript + Vite + Element Plus 前端：登录、交易、资产、订单与管理端页面 |

### 一致性与可靠性要点

- **幂等**：下单 `request_id` 与 `uk_request_id`、记账 `deal_no + user_id + 方向`、流水 `uk_flow_no`、日切 `trade_date` 批次、对账 `batch_no`，重复请求/重放不产生二次扣款或重复汇总。
- **资金安全**：冻结与流水同事务；佣金按整单口径（分笔按累计金额费率、末笔补足最低 5 元，冻结预估即上界）；成交/冻结/撤单流水号确定性派生；CHECK 约束兜底。
- **记账语义**：记账热路径与受理冻结采用条件 UPDATE，影响 0 行即视为不变量破坏（冻结不足/订单终态/超撮），直接告警并转人工，**不当作并发冲突重试**；超撮守卫进 SQL。
- **双侧记账**：一笔成交只发一条统一消息，买卖两侧在同一本地事务内完成（默认按微批合并事务提交），账户按 user_id、持仓按 (user_id, stock_code) 升序更新，规避交叉死锁；任务行同事务置完成，补偿兜底必达。
- **日切**：`trade_date` 唯一 + `settle_step` 断点续做，重复触发零副作用；T+1 按归属交易日冻结，日切只清 `today_buy_date <= 收盘日`，迟到旧交易日记账不复活冻结。
- **对账兜底**：运行期三方对账 + 验收期五项对账（资金 / 持仓 / 订单日汇总 / 成交权威明细 / 超撮），差异落 `reconcile_diff` 并告警。
- **分层红线**：match → order/account/position/stock，order 不反向依赖 match；分片键（user_id / deal_time）已预埋；缓存仅加速，任何不一致以 MySQL + 对账兜底。

### 单实例边界（集群前必须切换）

- `stocksim.lock.provider=local` 为**有界本地条带锁**，只保证单实例互斥；多实例必须切 `redisson`。
- 进程内权威行情缓存为单实例语义；多实例需引入跨进程失效（第三轮登记项）。
- 撮合按股票单活、清算按选主单活；striped 条带队列与盘口线程私有，不跨进程共享。

## 性能基线（2026-11-30 冻结）

测试形态：应用、JMeter、MySQL 同机（Windows 原生 MySQL 8.0.41），`local,loadtest` profile，striped 引擎，200 压测用户 / 8 只股票。

| 场景 | 口径 | 实测 | 冻结线 |
|------|------|------|--------|
| S1 受理 | 64 线程 / 60 秒 / 1100 到达率 | **399.63 TPS**，服务端 accept p99 37.62 ms | ≥380 TPS |
| S3 容量 | 200 并发 / 60 秒 / 1100 到达率 | **`C_loaded` 122.87 成交/s**（15,520 任务 / 63.156 s） | 122.87 成交/s |
| S2 持续成交 | 20 驱动对 / 60 秒 / 98.30 目标 | **101.89 成交/s**，booking p99 **2,553 ms** | 98.30 成交/s，p99 < 5 s |

对比里程碑：M6 基线 272.56 TPS / 84.83 成交/s / booking p99 18,111 ms；round-perf2 N1–N4 将受理提升 46.6%、容量提升 45%、S2 延迟压到 2.55 s。

**MySQL 容器化对比（同版本、同参数、同数据，仅存储/网络路径不同）**：容器（WSL2 + ext4 命名卷，宿主 3307）S1 283.44 TPS、`C_loaded` 70.51 成交/s、S2 booking p99 33,102 ms，单次提交 fsync 3.65 ms（Windows 1.34 ms）。同机混部形态下 **Windows 原生 MySQL 全胜，默认环境保持不变**；容器作为已验证的可选环境保留，不作为默认线依据。

**未达标与后续输入**：受理 1000 TPS 未达成，128 线程探针仅 +4.4% 而服务端 p99 升至 134 ms，单机混部为主要瓶颈；striped 后续已于 2026-12-09 切为默认，并在 round-perf3 继续完成 A1/A2/B 与 G4/G5 验证；第三轮以单实例 380 TPS / 122.87 成交/s 为扩容起点，通过分片/消费者扩容提升容量。

**round-perf3 后续结论（2026-12-14）**：A1/A2/B（批量开放订单锁、账户成交合并、缓存与查询减量、记账微批）已在标准配置启用；受理端 group commit（H2）验收为负优化并回退，相关代码与开关已删除。G5 定位本机压测驱动为主要瓶颈，**停止服务端性能优化**，后续如需重开须先确认 D0 业务峰值并提供外置/真正开环测量。

## 快速开始

环境：JDK 21 · Maven 3.8+ · MySQL 8.0 · Redis 5.0+（本地 6379）· Docker（跑 RocketMQ 4.9.x）。**Redis 与 RocketMQ 均为启动必需**。前端另需 Node.js 18+。

1. **初始化数据库**（核心 13 表 + 扩展 5 表 + 演示种子，均可重复执行）：
   ```sql
   CREATE DATABASE IF NOT EXISTS stock_sim DEFAULT CHARSET utf8mb4;
   ```
   依次执行 `sql/schema.sql`、`sql/schema_ext.sql`、`sql/seed.sql`。**schema_ext 为必需**：order_status_log、sys_operation_log、deal_booking_task 已接业务，缺表则第一笔成交/撤单即失败。

2. **启动中间件**（先于应用）：
   ```bash
   # RocketMQ namesrv + broker（brokerIP1=127.0.0.1，Windows 端口映射必需）
   docker compose -f docker/rocketmq-compose.yml up -d
   # Redis：本地服务监听 6379（无密码默认即可，有密码走 application-local.yml）
   ```

3. **配置本地密钥**（`application-local.yml` 已被 `.gitignore` 排除，切勿提交真实密钥）。二选一：
   - 在项目根新建 `application-local.yml`：
     ```yaml
     spring:
       datasource:
         password: <你的 MySQL 密码>
     stocksim:
       jwt:
         secret: <至少 32 字节的随机密钥>
     ```
   - 或设置环境变量 `MYSQL_PASSWORD`、`JWT_SECRET`（`application.yml` 以占位符读取）。

   **`JWT_SECRET` 必须配置**：未配置、为空、仍为公开默认值或不足 32 字节时应用拒绝启动。

4. **启动后端**：
   ```bash
   mvn spring-boot:run
   ```
   - 应用：`http://localhost:8080`（接口统一前缀 `/api`）
   - 接口文档（Knife4j）：`http://localhost:8080/doc.html`
   - 健康检查：`http://localhost:8080/actuator/health`

5. **启动前端（可选）**：
   ```bash
   cd web
   npm install
   npm run dev
   ```
   访问 `http://127.0.0.1:5173`，Vite 已将 `/api` 代理到 `http://localhost:8080`。

6. **演示账号**（种子）：`admin/admin123`（管理员）、`user01/123456`、`user02/123456`。user02 持初始持仓（600000×1000 + 000007×100）作撮合对手盘。

> 验收/冒烟建议冻结行情刷新以保证确定性：`mvn spring-boot:run -Dspring-boot.run.arguments=--stocksim.quote.refresh-interval-ms=3600000`。
> 记账统一走 MQ 异步，记账微批默认开启；撮合条带数 `stocksim.match.stripes=4`。

## 质量与验收

- **单元测试**：`mvn test` → **406 tests / 60 个测试类，0 failures / 0 errors / 21 skipped**。跳过项为依赖本地 MySQL/RocketMQ 的门控集成用例，按需开启：`-Dstocksim.mq.it=true`、`-Dstocksim.n2.it=true`、`-Dstocksim.n3.it=true`、`-Dstocksim.m3.it=true`（门控 IT 共用本地 `stock_sim` 库，建议逐项单独运行，避免补偿任务跨测试干扰）。
- **集成验收**：第一轮 A1–A18、第二轮 B1–B16、round-perf M0–M5、round-perf2 N1–N4、round-perf3 G1–G5 全部归档；压测样本按场景硬线复验：S2 全终态且双侧任务收敛、S3 排空后 pending/failed_tasks=0、所有样本五项对账全零、超撮零行、CHECK 违反 0、撤单零残留冻结。
- **关键场景**：统一 DEAL 双侧记账与重放幂等、消费者重启补齐、在途记账窗口撤单互斥、记账微批与回退路径、行情缓存命中/停 Redis 降级/刷新失效、布隆拒绝不存在代码、下单与行情限流、操作审计、并发日切选主、重启盘口重建与 deal_seq 不回退、T+1 次日卖出闭环、零股卖出费用封顶、striped kill -9 故障矩阵、统一消息双侧同事务与补偿必达。
- **验收归档**：[第一轮](docs/rounds/round1/02-集成验收记录.md) · [第二轮](docs/rounds/round2/02-集成验收记录.md) · [round-perf](docs/rounds/round-perf/02-集成验收记录.md) · [round-perf2 N4](docs/rounds/round-perf2/05-N4集成验收记录.md) · [round-perf3 G3](docs/rounds/round-perf3/05-G3统一诊断记录与后续决策.md) · [round-perf3 G4](docs/rounds/round-perf3/07-G4定标与驱动等价性结论.md) · [round-perf3 G5](docs/rounds/round-perf3/08-G5受理组批验收与优化终止决策.md)。
- **已知边界**：受理 1000 TPS 未达成，round-perf3 G5 已停止服务端性能优化；`local` 锁与进程内行情缓存仅单实例有效；运行时对账按 user_id 游标分批，单轮非全量快照。

## 性能压测

脚本位于 `loadtest/`，依赖 Node.js 18+、`mysql` 客户端与 JMeter 5.6.3（默认读 `target/tools/apache-jmeter-5.6.3`，可用 `JMETER_HOME` 覆盖）。

```powershell
# 1) 造压测数据：200 用户 / 8 只股票（含 3 只临时股票）
node loadtest/perf-data.cjs setup
node loadtest/perf-data.cjs tokens

# 2) 以压测 profile 启动应用：关闭限流、冻结行情刷新、开启 test-mode
java -jar target/paper-trade-0.0.1-SNAPSHOT.jar --spring.profiles.active=local,loadtest

# 3) 跑场景（S1 受理 / S2 持续成交 / S3 容量 / S4 混合；每轮 RUN_LABEL/MQ_TOPIC/MQ_CONSUMER_GROUP 必须唯一且包含 RUN_LABEL）
$env:RUN_LABEL='S1'; $env:ARRIVAL_RATE=1100
$env:MQ_TOPIC='STOCKSIM_DEAL_S1'; $env:MQ_CONSUMER_GROUP='stocksim-deal-S1'
node loadtest/run-scenario.cjs S1 64 60
$env:RUN_LABEL='S3'; $env:MEASURE_CAPACITY='1'
$env:MQ_TOPIC='STOCKSIM_DEAL_S3'; $env:MQ_CONSUMER_GROUP='stocksim-deal-S3'
node loadtest/run-scenario.cjs S3 200 60
$env:RUN_LABEL='S2'; $env:ARRIVAL_RATE=196.6; $env:S2_TARGET_DEAL_RATE=98.30
$env:MQ_TOPIC='STOCKSIM_DEAL_S2'; $env:MQ_CONSUMER_GROUP='stocksim-deal-S2'
node loadtest/run-scenario.cjs S2 20 60
# 轻量闭环驱动对照（可选）：S2/S3 与 JMeter 同口径；lite-equivalence 校验偏差硬门槛
node loadtest/run-scenario-lite.cjs S3 200 60
node loadtest/lite-equivalence.cjs <jmeterLabel> <liteLabel> [jmeterS2Label liteS2Label]

# 4) 对账与清理
node loadtest/perf-data.cjs reconcile
node loadtest/perf-data.cjs cleanup
```

- `perf-data.cjs`：`setup | reset | tokens | probe | probe-start | probe-wait | status | booking-lags | reconcile | cleanup`，通过 `MYSQL_HOST/MYSQL_PORT` 可指向容器 MySQL（3307）；未执行过 `setup` 时 `cleanup` 会跳过缺失的快照文件。
- `run-scenario.cjs`：生成 JMX、执行 JMeter、汇总 JTL、等待记账收敛、做对账并落 `target/perf/<label>-summary.json`；失败也保留摘要。
- `run-scenario-lite.cjs`：轻量 Node 闭环驱动（S2/S3），产物字段与 JMeter 驱动同构；`lite-equivalence.cjs` 按窗口成交速率偏差 ≤5%、下单 p99 偏差 ≤20% 给出等价性判定。
- `generate-jmx.cjs`：场景参数化（线程数、到达率、时长、用户 CSV）。摘要与 JMX/JTL 均为一次性证据，不提交仓库。
- `application-loadtest.yml` 位于 `src/main/resources/`，使用 `--spring.profiles.active=local,loadtest` 时随 classpath 生效（含 Hikari 连接池、关闭限流与行情刷新、开启 test-mode 等压测配置）。

## 文档导航

> 按 design（设计基线）/ rounds（轮次档案）/ guides（操作指南）/ appendix（附录）分组，完整索引与归档约定见 [docs/README](docs/README.md)。

| 文档 | 内容 |
|------|------|
| [01-需求与边界](docs/design/01-需求与边界.md) | 项目定位、角色、A 股交易规则口径、业务边界、验收链路、非功能指标 |
| [02-架构设计](docs/design/02-架构设计.md) | 技术选型、分层架构、分布式技术落地、striped 撮合引擎、部署与集群演进 |
| [03-数据库设计](docs/design/03-数据库设计.md) | 18 张表、分库分表、读写分离、一致性与高可用 |
| [04-核心模块设计](docs/design/04-核心模块设计.md) | 10 个领域模块职责、关键实现、模块间调用链 |
| [05-接口设计](docs/design/05-接口设计.md) | REST 端点清单、统一约定、错误码 |
| [06-开发路线图](docs/design/06-开发路线图.md) | 各轮开发计划、性能专项插入说明、阶段简化口径与验收标准 |
| [第一轮开发规划](docs/rounds/round1/01-开发规划.md) / [集成验收](docs/rounds/round1/02-集成验收记录.md) | 单库业务执行计划与 A1–A18 验收归档 |
| [第二轮开发规划](docs/rounds/round2/01-开发规划.md) / [集成验收](docs/rounds/round2/02-集成验收记录.md) | Redis / RocketMQ 接入计划与 B1–B16 验收归档 |
| [第二轮开发过程记录](docs/rounds/round2/03-开发过程记录.md) / [代码审查问题清单](docs/rounds/round2/04-代码审查问题清单.md) | M0–M6 过程证据；16 条审查问题及整改 |
| [round-perf 开发规划](docs/rounds/round-perf/01-开发规划.md) / [集成验收](docs/rounds/round-perf/02-集成验收记录.md) | striped 引擎、组提交、fail-stop 计划与 M0–M5 验收 |
| [round-perf 基线压测](docs/rounds/round-perf/03-基线压测报告.md) / [升级压测对比](docs/rounds/round-perf/04-升级压测对比报告.md) / [问题复盘](docs/rounds/round-perf/05-开发问题复盘.md) | M0 基线、M6 未达标结论与复盘 |
| [round-perf2 开发规划](docs/rounds/round-perf2/01-开发规划.md) | N1–N4 优化范围、口径与红线 |
| [round-perf2 N1](docs/rounds/round-perf2/02-集成验收记录.md) / [N2](docs/rounds/round-perf2/03-N2集成验收记录.md) / [N3](docs/rounds/round-perf2/04-N3集成验收记录.md) / [N4](docs/rounds/round-perf2/05-N4集成验收记录.md) | 逐里程碑验收与环境迁移 |
| [round-perf2 优化压测对比](docs/rounds/round-perf2/06-优化压测对比报告.md) / [开发问题复盘](docs/rounds/round-perf2/07-开发问题复盘.md) | 终局对比、冻结线与第三轮输入 |
| [round-perf3 开发规划](docs/rounds/round-perf3/01-开发规划.md) / [G1](docs/rounds/round-perf3/02-G1集成验收记录.md) / [G2](docs/rounds/round-perf3/03-G2集成验收记录.md) / [效果复核](docs/rounds/round-perf3/04-优化效果复核与后续决策.md) | round-perf3 里程碑规划与逐阶段验收 |
| [round-perf3 G3 统一诊断](docs/rounds/round-perf3/05-G3统一诊断记录与后续决策.md) / [06-后续开发规划](docs/rounds/round-perf3/06-后续开发规划.md) | G3 A1+A2+B 效果与 H 批规划 |
| [round-perf3 G4 定标](docs/rounds/round-perf3/07-G4定标与驱动等价性结论.md) / [G5 验收与终止决策](docs/rounds/round-perf3/08-G5受理组批验收与优化终止决策.md) | H 批收口：驱动等价性结论、G4 基准、H2 回退与停止服务端优化决策 |
| [系统操作与前端引入评估](docs/guides/01-系统操作与前端引入评估.md) | 手动全链路操作指南（curl/Knife4j）、交互限制与前端引入评估（前端已落地，见 `web/`） |
| [高性能撮合演进](docs/appendix/01-高性能撮合演进.md) | 面试知识扩展，**不属于当前实现范围** |

## 目录结构

```
paper-trade/
├── src/main/java/com/stocksim/   9 个业务模块（auth/user/account/position/order/match/mq/settlement/stock）+ common 底座 + 启动类（212 个 Java 源文件）
├── src/test/java/                406 个用例（60 个测试类，其中 21 个门控集成用例默认跳过）
├── sql/                          18 张表 DDL + 演示种子
├── docker/                       RocketMQ 4.9.x compose 与 broker 配置
├── web/                          Vue 3 前端（Vite :5173，代理 /api → :8080）
├── loadtest/                     JMeter/lite 压测驱动、数据造数与对账脚本
└── docs/                         设计基线 / 轮次档案 / 操作指南 / 附录
```

## 脚本

- `sql/schema.sql`：核心 13 表 DDL（`IF NOT EXISTS` 可重复执行）
- `sql/schema_ext.sql`：扩展 5 表 DDL（stock_price_tick / order_status_log / risk_rule / sys_operation_log / deal_booking_task）。order_status_log / sys_operation_log / deal_booking_task 已接业务；tick / risk_rule 为后续轮次预留
- `sql/seed.sql`：演示种子（5 只股票 + 行情初始化 + 管理员/测试用户 + user02 初始持仓与流水，`INSERT IGNORE` 可重复执行）
- `docker/rocketmq-compose.yml`：RocketMQ 4.9.x namesrv + broker（brokerIP1=127.0.0.1、broker 堆 512m、autoCreateTopicEnable）
- `loadtest/perf-data.cjs`：压测数据造数/重置/令牌/探针/对账/清理
- `loadtest/run-scenario.cjs` / `generate-jmx.cjs`：S1–S4 场景执行与 JMX 生成
- `loadtest/run-scenario-lite.cjs` / `lite-equivalence.cjs`：轻量 Node 闭环驱动与等价性对照校验
- `web/`：Vue 3 前端工程（`npm run dev` / `npm run build`）

## 开发轮次

第一轮 单库基础业务 → 第二轮 Redis / RocketMQ 接入 → 性能专项 round-perf（striped 引擎，M6 未达标）→ 性能专项二轮 round-perf2（单机优化与基线冻结，默认切 striped）→ 性能专项三轮 round-perf3（批量锁/合并结算/记账微批与 G1–G5，G5 停止服务端优化）→ 第三轮 分库分表与主从 → 第四轮 完整清算、三方对账与指标验证。每轮是最终架构的子集，包结构、表名、状态机语义一次定准，后续只加中间件与路由。

## 技术栈

- **已用**：JDK 21 · Spring Boot 3.2.11 · MyBatis-Plus 3.5.7 · MySQL 8.0（实测 8.0.41）· Redis 5.0+（实测 5.0.14，缓存/布隆/分布式锁/限流）· Redisson 3.25.0 · RocketMQ 4.9.5（rocketmq-spring-boot-starter 2.3.1 / client 5.3.0）· JJWT 0.12.6 · Knife4j 4.4.0 · spring-security-crypto（仅 BCrypt）· Spring Boot Actuator（指标/SLO）
- **前端**：Vue 3.5 · TypeScript 5.6 · Vite 6 · Element Plus 2.9 · Pinia 2.3 · Vue Router 4.5 · Axios
- **测试/压测**：JUnit 5 / Spring Boot Test · JMeter 5.6.3（本地外部工具，不入 `pom.xml`）· Node.js 压测脚本
- **后续轮次规划（尚未引入）**：ShardingSphere-JDBC 5.5.x（分库分表与读写分离）
