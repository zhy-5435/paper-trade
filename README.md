# paper-trade 股票模拟交易系统

模拟 A 股交易规则的证券交易后端演示系统：全链路虚拟资金 + 模拟行情，无真实交易/支付对接。项目沿「单库基础业务 → 分布式架构」四轮路线演进，核心展示金融级数据一致性、撮合引擎与分布式/海量数据存储优化能力。

> **当前进度：第二轮（Redis / RocketMQ 中间件接入）已完成并通过集成验收** —— B1–B16 全过、A 系列异步复验数值与第一轮一致、资金/持仓/订单-日汇总/成交明细四条对账 SQL 零差异、代码审查问题清单整改中、单元测试 301 绿（47 个测试类）。
> 第三/四轮（分库分表与主从、清算对账与压测）为规划演进，**尚未实现**，详见 [06-开发路线图](docs/design/06-开发路线图.md)。

## 已实现（第一、二轮）

MySQL 8 权威存储 + 内存撮合 + Redis 缓存/锁/限流 + RocketMQ 异步记账。九大领域模块 + common 底座：

| 模块 | 能力 |
|------|------|
| auth / user | 注册自动开户、JWT 登录（secret 启动 fail-fast 校验）、管理端角色拦截、用户资料维护 |
| account | 入金/出金（requestId 幂等）、冻结/解冻、资金流水、余额与总资产查询、账户分布式锁 |
| position | 持仓与实时市值、内部增减仓/冻结解冻、T+1 可卖校验、持仓流水 |
| order | 下单校验链（涨跌停/整手/停牌/资金/持仓/T+1）、下单冻结、requestId 幂等、订单状态机、用户主动撤单（在途记账互斥）、order_status_log 全场景落日志 |
| match | 内存盘口撮合（afterCommit 触发、resting 挂单价成交、部分成交比例解冻、停牌停撮、自成交防护）、成交流水、deal_seq 全局单调、重启盘口重建、撮合/撤单股票分布式锁 |
| mq | RocketMQ 事务消息异步记账（本地事务 + 回查）、买卖分 tag 顺序消费、B5/S6 幂等前置、记账任务状态闭环（确定性失败/死信转人工补记）、死信告警、补偿任务（扫全量未记账 + 历史回填） |
| settlement | 最小日切三步（过期撤单解冻 → 行情日切 → today_buy 按归属日清零）、settlement_batch 批次驱动（trade_date 唯一 + settle_step 断点续做，重复触发幂等）、T+1 日期归属与在线记账解耦、清算选主锁防并发、乐观锁 CAS 重试 |
| stock | 股票管理、行情查询与刷新（随机游走）、停牌/复牌/退市、行情短 TTL 缓存 + 股票长 TTL 缓存 + 布隆过滤器（Redis 故障读降级） |
| common | 统一返回与错误码、雪花 ID、交易日历、金额精度、traceId 链路、全局异常处理、操作审计（sys_operation_log）、接口限流（Redisson RRateLimiter） |

**一致性要点**：requestId 幂等去重、乐观锁 CAS + 新事务重试、资金/持仓冻结解冻勾稽、佣金整单口径（分笔按累计金额费率、末笔补足最低 5 元，冻结预估即上界）、流水不可变审计、事务消息回查只查 deal_record 权威事实、记账幂等前置 + 补偿重放、撤单在途记账检查（Σdeal_qty vs matched_qty）、日切批次幂等（trade_date 唯一 + settle_step 断点续做，重复触发零副作用）、T+1 买入按归属交易日冻结（today_buy_date，日切只清 <= 收盘日，迟到旧交易日记账不复活冻结、次日成交不被误清）、四条对账 SQL（资金/持仓/订单-日汇总/成交权威明细）零差异。分层红线：match → order/account/position/stock，order 不反向依赖 match；分片键已预埋。缓存仅加速，任何不一致以 MySQL + 对账兜底。

## 快速开始

环境：JDK 21 · Maven 3.8+ · MySQL 8.0 · Redis 5.0+（本地 6379）· Docker（跑 RocketMQ 4.9.x）。**Redis 与 RocketMQ 均为启动必需**（默认 `stocksim.deal.notify=mq`，锁/缓存/限流依赖 Redisson）。

1. **初始化数据库**（核心 13 表 + 扩展表 + 演示种子，均可重复执行）：
   ```sql
   CREATE DATABASE IF NOT EXISTS stock_sim DEFAULT CHARSET utf8mb4;
   ```
   依次执行 `sql/schema.sql`、`sql/schema_ext.sql`、`sql/seed.sql`。**schema_ext 为必需**：第二轮每笔成交/撤单写 order_status_log、审计写 sys_operation_log、成交记账状态写 deal_booking_task，缺表则第一笔成交/撤单即失败。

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

   **`JWT_SECRET` 必须配置**：未配置、为空、仍为公开默认值或不足 32 字节时应用拒绝启动（fail-fast）。

4. **启动**：
   ```bash
   mvn spring-boot:run
   ```
   - 应用：`http://localhost:8080`
   - 接口文档（Knife4j）：`http://localhost:8080/doc.html`
   - 健康检查：`http://localhost:8080/actuator/health`

5. **演示账号**（种子）：`admin/admin123`（管理员）、`user01/123456`、`user02/123456`。user02 持初始持仓（600000×1000 + 000007×100）作撮合对手盘。

> 验收/冒烟时建议冻结行情刷新以保证确定性：`mvn spring-boot:run -Dspring-boot.run.arguments=--stocksim.quote.refresh-interval-ms=3600000`。
> 异步记账为默认模式；如需第一轮同步基线对比，可加 `--stocksim.deal.notify=sync`。

## 质量与验收

- **单元测试**：`mvn test` → 301 tests / 47 个测试类，0 failures / 0 errors / 1 skipped（跳过项为走真实 broker 的 MQ 集成测试，`-Dstocksim.mq.it=true` 时启用）。
- **集成验收**：第二轮 §7.3 B1–B16 全过；A 系列核心用例异步复验数值与第一轮一致；§7.4 四条对账 SQL 零差异；order_status_log 与订单终态抽查零不一致。
- **关键场景**：异步买卖记账与重放幂等、消费者重启补齐、事务消息 UNKNOWN 回查、在途记账窗口撤单互斥、行情缓存命中/停 Redis 降级/刷新失效、布隆拒绝不存在代码、下单与行情限流、操作审计、并发日切选主、重启盘口重建与 deal_seq 不回退、T+1 次日卖出闭环、零股卖出费用封顶。
- **验收归档**：[第一轮集成验收记录](docs/rounds/round1/02-集成验收记录.md) · [第二轮集成验收记录](docs/rounds/round2/02-集成验收记录.md)（含实测证据与对账快照）。
- **已知问题**：收官后静态审查核实出 16 条问题（P0×4），见 [第二轮代码审查问题清单](docs/rounds/round2/04-代码审查问题清单.md)，修复推进中。

## 文档导航

> 文档按 design（设计基线）/ rounds（轮次档案）/ guides（操作指南）/ appendix（附录）分组，完整索引与归档约定见 [docs/README](docs/README.md)。

| 文档 | 内容 |
|------|------|
| [01-需求与边界](docs/design/01-需求与边界.md) | 项目定位、角色、A股交易规则口径、业务边界、验收链路、非功能指标 |
| [02-架构设计](docs/design/02-架构设计.md) | 技术选型、分层架构、分布式技术落地、撮合引擎、部署与集群演进 |
| [03-数据库设计](docs/design/03-数据库设计.md) | 18 张表、分库分表、读写分离、一致性与高可用 |
| [04-核心模块设计](docs/design/04-核心模块设计.md) | 10 个领域模块职责、关键实现、模块间调用链 |
| [05-接口设计](docs/design/05-接口设计.md) | REST 端点清单、统一约定、错误码 |
| [06-开发路线图](docs/design/06-开发路线图.md) | 四轮开发计划、阶段简化口径与验收标准 |
| [第一轮开发规划](docs/rounds/round1/01-开发规划.md) | 第一轮执行计划：现状盘点、口径速查、里程碑 WBS、验收用例与风险 |
| [第一轮集成验收记录](docs/rounds/round1/02-集成验收记录.md) | 第一轮收官验收归档：A1–A18 结果、三条对账 SQL 零差异、单测与日切/重启证据 |
| [第二轮开发规划](docs/rounds/round2/01-开发规划.md) | 第二轮执行计划：Redis 缓存/锁、RocketMQ 异步记账、撤单、审计与限流，M0–M6 里程碑 |
| [第二轮集成验收记录](docs/rounds/round2/02-集成验收记录.md) | 第二轮收官验收归档：B1–B16 结果、A 系列异步复验、四条对账 SQL 零差异 |
| [第二轮开发过程记录](docs/rounds/round2/03-开发过程记录.md) | M0–M6 逐里程碑执行过程与 DoD 证据 |
| [第二轮代码审查问题清单](docs/rounds/round2/04-代码审查问题清单.md) | 收官后全量静态审查：16 条核实问题、优先级与建议修复顺序 |
| [系统操作与前端引入评估](docs/guides/01-系统操作与前端引入评估.md) | 手动全链路操作指南（curl/Knife4j）、交互限制、前端引入分阶段评估与一键演示脚本 |
| [高性能撮合演进](docs/appendix/01-高性能撮合演进.md) | 面试知识扩展，**不属于当前实现范围** |

## 脚本

- `sql/schema.sql`：核心 13 表 DDL（`IF NOT EXISTS` 可重复执行）
- `sql/schema_ext.sql`：扩展 5 表 DDL（stock_price_tick / order_status_log / risk_rule / sys_operation_log / deal_booking_task）。**第二轮起必需**（order_status_log / sys_operation_log / deal_booking_task 已接业务；tick / risk_rule 为后续轮次预留）
- `sql/seed.sql`：演示种子数据（5 只股票 + 行情初始化 + 管理员/测试用户 + user02 初始持仓与流水，`INSERT IGNORE` 可重复执行）
- `docker/rocketmq-compose.yml`：RocketMQ 4.9.x namesrv + broker（brokerIP1=127.0.0.1、broker 堆 512m、autoCreateTopicEnable）

## 开发轮次

1. **单库基础业务**（无中间件，内存撮合）✅ 已完成并通过验收 → 2. **Redis / RocketMQ 接入** ✅ 已完成并通过验收 → 3. **分库分表与主从** → 4. **清算对账与压测**

## 技术栈

- **已用**：JDK 21 · Spring Boot 3.2.11 · MyBatis-Plus 3.5.7 · MySQL 8.0 · Redisson 3.25.0（Redis 5.0+：缓存/布隆/分布式锁/限流）· rocketmq-spring-boot-starter 2.3.1（client 5.3.0，broker 4.9.x：事务消息异步记账）· JJWT 0.12.6 · Knife4j 4.4.0 · Hutool 5.8 · spring-security-crypto（仅 BCrypt）
- **后续轮次规划**（尚未引入）：ShardingSphere-JDBC 5.5