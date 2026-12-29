# V9.2 阶段 A01：V9.1 基线核对与重建基线登记

- 任务号：`A01` / 关联问题：`P1-11`、`P1-12`
- 核对日期：2026-12-29
- 基线判定：**重建基线（Reconstructed Baseline）**，以提交 `ea16206` 作为 V9.2 开发与外测的基准 A（`Benchmark A`）

---

## 1. 历史数据与提交对应关系核查

1. [ai-v91-loadtest-raw.json](../docs/ai-v91-loadtest-raw.json) 中的 4 轮压测时间戳为 `2026-12-23T02:52:25Z` 至 `2026-12-23T06:17:18Z`（东八区 `10:52–14:17`），JSON 内未记录 Git commit SHA 或构建制品摘要。
2. 包含 V9.1 微批确认与批查单核心改动的提交为 `bb65c0fce2cac44d0f7f9211a9df230e0f1000c8`（提交时间 `2026-12-23 20:20:30 +08:00`，晚于历史压测约 6 小时），因此无法证明历史压测二进制与某一已提交哈希逐字节一致，按 A01 规则标记为 **重建基线**。
3. 核对 `bb65c0f..ea16206` 在 `lingcanvas-ai/`、`deploy/ai/`、`sql/ai/`、`scripts/ai/` 与 `pom.xml` 的全部差异：
   - **零改动模块**：`lingcanvas-ai-campaign-service`、`lingcanvas-ai-order-service`、`lingcanvas-ai-pay-service`、`lingcanvas-outbox-framework`、`lingcanvas-rocketmq-framework`、`deploy/ai/*`、`scripts/ai/Test-CampaignLoad.py`、`sql/ai/01..36`（除 `06-local-catalog.sql` 和 `27-style-templates.sql` 外）。
   - **唯一 `lingcanvas-ai` 代码差异**：`lingcanvas-ai-trade` 中的 `CatalogCache` / `CatalogConfiguration` 增加了 Redis Pub/Sub 跨副本 L1 缓存失效；而在 `deploy/ai/compose.yaml` 中 `AI_CATALOG_CACHE_ENABLED` 默认为 `false`，秒杀压测路径未启用该开关。
   - **结论**：登记 `ea16206` 为可完整还原的 **V9.1 重建基线（Benchmark A）**；外测（H 阶段）须在同机同环境下重跑 `ea16206` 作为实际对照组，不得直接把历史单轮 JSON 当作硬性对照结果。

---

## 2. 依赖与运行环境清单

| 组件 | 基线版本 / 镜像 | 来源位置 |
|---|---|---|
| JDK / 语言级别 | Java 17（本地验证 `17.0.3.1`，Compose `maven:3.9.11-eclipse-temurin-17`） | [pom.xml](../pom.xml#L49) / [compose.yaml](../deploy/ai/compose.yaml#L213) |
| Spring Boot / Cloud | `3.3.0` / `2023.0.2` / Cloud Alibaba `2023.0.1.0` | [pom.xml](../pom.xml#L52-L54) |
| RocketMQ Client / Broker | `rocketmq-client-java:5.0.7` / `apache/rocketmq:5.2.0` | [lingcanvas-rocketmq-framework/pom.xml](../lingcanvas-ai/lingcanvas-rocketmq-framework/pom.xml#L15) / [compose.yaml](../deploy/ai/compose.yaml#L40) |
| MySQL | `mysql:8.0`（`TZ=UTC`，`innodb_flush_log_at_trx_commit=1` 默认严格落盘，`buffer_pool=512M`，`log_file_size=256M`，`io_capacity=2000/4000`，`max_connections=300`） | [compose.yaml](../deploy/ai/compose.yaml#L3-L13) |
| Redis | 通用缓存 `redis:7.2`；活动专用 `campaign-redis`（`redis:7.2`，`--appendonly yes --maxmemory 128mb --maxmemory-policy noeviction`） | [compose.yaml](../deploy/ai/compose.yaml#L23-L38) |
| RocketMQ Broker 配置 | `autoCreateTopicEnable=false`、`autoCreateSubscriptionGroup=true`、`defaultTopicQueueNums=2`、`flushDiskType=SYNC_FLUSH` | [broker.conf](../deploy/ai/broker.conf) |

---

## 3. 配置对照清单（本地压测 Compose vs 生产示例 vs 应用默认值）

| 配置项 | 本地 Compose 压测值 ([compose.yaml](../deploy/ai/compose.yaml)) | 生产示例值 ([production.env.example](../deploy/ai/production.env.example)) | 应用默认值 (`application.yml` / 代码) |
|---|---|---|---|
| `AI_CAMPAIGN_DB_POOL_SIZE` | `24` | `5` | `5` |
| `AI_ORDER_DB_POOL_SIZE` | `16` | 未显式覆盖（继承 `16`） | `16` |
| `AI_CAMPAIGN_CONFIRM_PER_ACTIVITY` | `2` | `1` | `1` |
| `AI_CAMPAIGN_CONFIRM_WAIT_MS` | `300` | `200` | `200` |
| `AI_MQ_THREADS_CAMPAIGN_CONFIRM` | `3` *(SimpleConsumer 未读取，已失效)* | `3` *(已失效)* | `3` |
| `AI_CAMPAIGN_OUTBOX_BATCH` | `32` | `8` | `8` |
| `AI_CAMPAIGN_OUTBOX_SENDERS` | `4` | `1` | `1` |
| `AI_CAMPAIGN_OUTBOX_DB_OPERATIONS` | `2` | `1` | `1` |
| `AI_CAMPAIGN_OUTBOX_SCAN_MS` | `200` | `2000` | `2000` |
| `AI_ORDER_OUTBOX_SENDERS` | `4` | `1` | `1` |
| `AI_ORDER_OUTBOX_DB_OPERATIONS` | `2` | `1` | `1` |
| `AI_MQ_THREADS_ORDER_CREATE` | `16` | `0`（RocketMQ 默认 20） | `0` |
| `AI_CAMPAIGN_RATE` / `BURST` | `200` / `400` | 未显式覆盖 | `50` / `100` |
| `AI_CAMPAIGN_ADMISSION_BUCKETS` | `16` | `16` | `16` |
| `AI_CAMPAIGN_ADMISSION_MAX_QUEUED` | `1024` | 未显式覆盖 | `256` |
| `AI_CAMPAIGN_MAX_HOLDS` | `10000` | 未显式覆盖 | `10000` |
| `AI_CAMPAIGN_REPLAY_READS` | `2` | `1` | `1` |
| `AI_CAMPAIGN_DB_WAIT_MS` | `200` | `100` | `100` |
| `AI_CAMPAIGN_PROJECTION_BATCH_SIZE` | `64`（`claimSize = min(32, batchSize) = 32`） | 未显式覆盖 | `32` |
| `AI_RECONCILIATION_ENABLED` | `false` | `false` | `false` |
| `AI_CATALOG_CACHE_ENABLED` | `false` | `false` | `false` |
| `spring.transaction.default-timeout` | `3s`（Campaign） | `3s`（Campaign） | `3s`（Campaign） |
| JDBC `rewriteBatchedStatements` | 未配置（默认 `false`） | 未配置（默认 `false`） | 未配置（默认 `false`） |

---

## 4. 数据库与消息初始化方式

1. **MySQL Schema 顺序**：基础建库与建表 `01-campaign.sql`、`02-order.sql`、`03-pay.sql`、`04-creation.sql`、`05-local-auth.sql`、`06-local-catalog.sql`，随后按编号依次应用 `07`～`38` 增量迁移与 `local-offers.sql`（测试隔离库按 [With-CreationTestDb.ps1](../scripts/ai/With-CreationTestDb.ps1) 执行并重复执行升级迁移以验证幂等性）。
2. **RocketMQ 主题初始化**（[Start-Infrastructure.ps1](../scripts/ai/Start-Infrastructure.ps1#L54-L60)）：
   - `NORMAL`（`r=2, w=2`）：`ai-v0-probe`、`ai-v1b-probe`、`ai-campaign-confirm`、`ai-order-create`、`ai-order-terminate`、`ai-payment-close-requested`、`ai-payment-closed`、`ai-order-closed`、`ai-payment-confirmed`、`ai-order-paid`、`ai-credit-granted`、`ai-task-ready`、`ai-catalog-cdc`
   - `DELAY`（`r=2, w=2`）：`ai-v0-delay`、`ai-order-expire`

---

## 5. 基准 A 还原与构建命令（仅登记，本任务不发压）

```powershell
# 1. 从干净工作树检出 V9.1 重建基线
git worktree add ../lingcanvas-baseline-a ea16206

# 2. 构建基准 A 的 lingcanvas-ai 模块制品
mvn -pl lingcanvas-ai -am package -DskipTests
```

- 历史参考数据：[docs/ai-v91-loadtest-raw.json](../docs/ai-v91-loadtest-raw.json)（100 QPS: 96.60 单/秒, 97.77%, P99 1,265ms, 排空 0.32s；150 QPS: 146.08 单/秒, 99.64%, P99 1,031ms, 排空 0.41s；200 QPS: 154.98 单/秒, 79.65%, P99 1,332ms, 排空 0.35s）。
- 已知历史报告口径说明：`--lookup-qps 200` 仅用于发压结束后回查，历史三轮 `live_status_polls` 均为空 `{}`。
