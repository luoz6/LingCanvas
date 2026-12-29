# V9.2 E03 部署配置核验、无效参数修复与双份脱敏生效配置

> 对应任务：`E03`（整改方案第 8 节、执行清单 E 阶段）。  
> 核对范围：[compose.yaml](../deploy/ai/compose.yaml)、[compose.production.yaml](../deploy/ai/compose.production.yaml)、[production.env.example](../deploy/ai/production.env.example) 与各微服务 `application.yml` / Java 源码 `@Value` 绑定。  
> 下文生效配置均经 `docker compose config` 实测渲染，**所有密钥与密码均已脱敏为 `__REDACTED__`**。

---

## 1. 本地压测配置与发布示例配置关键差异对照

| 维度 | 参数 / 资源 | 本地 Compose (`compose.yaml`) | 发布示例 (`compose.yaml` + `compose.production.yaml` + `production.env.example`) | 源码绑定与核查结论 |
|---|---|---:|---:|---|
| Campaign DB 连接池 | `AI_CAMPAIGN_DB_POOL_SIZE` | `24` | `5` | 生效：`application.yml` → `hikari.maximum-pool-size` 与 `CampaignDbBudget` |
| Campaign DB 许可等待 | `AI_CAMPAIGN_DB_WAIT_MS` | `200` | `100` | 生效：`CampaignDbBudget` |
| Campaign 重放核验并发 | `AI_CAMPAIGN_REPLAY_READS` | `2` | `1` | 生效：`CampaignDbBudget`（池为 5 时共享准入许可） |
| Campaign 单活动确认并发 | `AI_CAMPAIGN_CONFIRM_PER_ACTIVITY` | `2` | `1` | 生效：`CampaignConfirmation` 按活动 `Semaphore` |
| Campaign 确认等锁 | `AI_CAMPAIGN_CONFIRM_WAIT_MS` | `300` | `200` | 生效：`CampaignConfirmation` |
| Campaign 确认工作线程 | `AI_MQ_THREADS_CAMPAIGN_CONFIRM` | `3` | `3` | **已修复接入**：原 `SimpleConsumer` 硬编码 `max(2, perActivity)` 导致该参数无效；现由 `RocketTransport.configuredConsumerThreads("campaign-confirm")` 接入 `CampaignConfirmation.resolveWorkerCount`，启动日志明确打印 `configuredThreads` 与 `effectiveWorkers` |
| Campaign 确认微批/隔离 | `AI_CAMPAIGN_CONFIRM_{PULL_SIZE,MAX_BATCH,RETRY_BATCH,MAX_TX_ATTEMPTS,MAX_SPLIT_DEPTH,INVISIBLE_SECONDS}` | `32 / 32 / 4 / 12 / 5 / 15` | `32 / 32 / 4 / 12 / 5 / 15` | **已补齐透传**：同步加入 `compose.yaml` 与 `production.env.example`，支撑 H02 分档（`32/24/16/8/4/1`） |
| Campaign Outbox | `SENDERS / DB_OPS / BATCH / SCAN_MS` | `4 / 2 / 32 / 200` | `1 / 1 / 8 / 2000` | 生效：`OutboxConfiguration` → `OutboxRelay`（启动日志输出实际槽数与 `reservedCoreSlot`） |
| Campaign 队列准入 | `AI_CAMPAIGN_ADMISSION_BUCKETS / MAX_QUEUED` | `16 / 1024` | `16 / 1024` | 生效：Spring Boot `ConfigurationPropertySources` 宽松绑定至 `ai.campaign.admission.{buckets,max-queued}`（单元测试已实测） |
| Campaign 占位上限 | `AI_CAMPAIGN_MAX_HOLDS` | `10000` | `10000` | 生效：`CampaignQueueRedis`；`campaign-redis` 内存 `128mb` + `noeviction` |
| Order DB 连接池 | `AI_ORDER_DB_POOL_SIZE` | `16` | `16` | **已显式补全**至 `production.env.example`（原缺省隐式继承 16） |
| Order Outbox | `AI_ORDER_OUTBOX_SENDERS / DB_OPERATIONS` | `4 / 2` | `1 / 1` | 生效：`OutboxRelay`（单发送器无独立 CORE 槽；4 发送器时 0 号槽专守 CORE） |
| Order 建单消费线程 | `AI_MQ_THREADS_ORDER_CREATE` | `16` | `0`（SDK 默认 `20`） | **已标注并日志透明化**：`0` 时跳过 `setConsumptionThreadCount`，实际使用 RocketMQ PushConsumer SDK 默认 20 线程；已在 `RocketTransport.subscribe` 启动日志与 `production.env.example` 注释标明 |
| Pay 连接池 & 渠道 | `hikari.maximum-pool-size` / `AI_MOCK_PAYMENT` | `5` / `true` | `5` / `true` | 生效；发布说明 [ai-v7.2-release.md](../docs/ai-v7.2-release.md#L39) 明确本轮保持模拟支付 |
| Creation 堆与连接池 | `LC_CREATION_HEAP_MIB` / `LC_CREATION_POOL_SIZE` | `384 MiB` / `5` | `384 MiB` / `5` | 生效：`compose.production.yaml` 显式透传 `SPRING_DATASOURCE_HIKARI_MAXIMUM_POOL_SIZE` |
| 对账与运营写开关 | `AI_RECONCILIATION_ENABLED` / `AI_OPS_WRITES_ENABLED` | `false` / `false` | `false` / `false` | 生效：默认均关闭，启用前须在 H 阶段先测资源开销 |
| 卷前缀隔离 | `campaign-redis-data` 等 6 个命名卷 | `lingcanvas-ai-v0_*` | `lingcanvas-production_*` | **已修复隔离缺陷**：原 `compose.production.yaml` 漏覆盖 `campaign-redis-data`，合并后会落入 `lingcanvas-ai-v0_campaign-redis-data`；现已补齐 `${LC_RELEASE_VOLUME_PREFIX}_campaign-redis-data` |
| 端口与容器文件系统 | 主机暴露端口 / `read_only` | 暴露 MySQL(`13316`)、Redis(`16389`)、Proxy(`18081`)、各微服务端口；绑定本地 target JAR | 重置所有内部端口仅暴露 Nginx `80/443`；只读根文件系统 + `/tmp` tmpfs；内部网络 `internal: true` | 生效：`docker compose config` 已核实 |

---

## 2. 无效 / 易误解参数处置清单

1. **`AI_MQ_THREADS_CAMPAIGN_CONFIRM`（修复并重新接入）**
   - 原状：`CampaignConfirmation` 使用 RocketMQ `SimpleConsumer`，`RocketTransport.simpleSubscribe` 未读取 `consumer-threads`，工作线程池被硬编码为 `Math.max(2, perActivity)`。
   - 修复：在 `RocketTransport` 新增 `configuredConsumerThreads(String group)`，由 `CampaignConfirmation.resolveWorkerCount(configuredThreads, perActivity)` 实际控制 `campaign-confirm-batch-*` 线程数（校验 `1..16`，为 `0` 时回退 `max(2, perActivity)`，低于 `perActivity` 时输出 `WARN`），并在启动日志打印 `configuredThreads` 与 `effectiveWorkers`。
2. **`AI_MQ_THREADS_ORDER_CREATE=0`（保留语义、显式标明）**
   - 原状：设为 `0` 时不调用 `setConsumptionThreadCount`，RocketMQ Java SDK 默认启动 20 个消费线程，易被误以为“单线程或关闭”。
   - 处理：保留现有语义避免意外改变旧配置吞吐；在 `RocketTransport.subscribe` 启动日志显式打印 `effectiveThreads=20 (sdk-default)`，并在 `production.env.example` 补充注释。
3. **`campaign-redis-data` 发布卷前缀漏覆盖（修复隔离缺陷）**
   - 原状：`compose.production.yaml` 覆盖了 `canal-cursor`、`mysql-data`、`broker-data`、`object-data`、`wan-receipts`，唯独遗漏 `campaign-redis-data`，合并后继承了本地默认前缀 `lingcanvas-ai-v0_`。
   - 修复：在 `compose.production.yaml` 补齐 `campaign-redis-data: name: ${LC_RELEASE_VOLUME_PREFIX}_campaign-redis-data`，确保发布栈与任何隔离压测栈绝不共享活动 Redis 持久化卷。
4. **启动期生效参数日志（零密钥）**
   - `TradeConfiguration.effectiveRuntimeConfigLogger`、`OutboxRelay.wake`、`RocketTransport.subscribe/simpleSubscribe`、`CampaignConfirmation.campaignConfirmationConsumer` 启动时均输出实际生效连接池、Outbox 槽数/批量、MQ 消费线程数与开关状态，便于 H 阶段核对运行态参数。

---

## 3. 测试环境资源隔离核验清单

H 阶段任何独立压测栈必须满足以下全部条件（由 F12 复位/前置检查工具自动核验）：
- 独立 `COMPOSE_PROJECT_NAME` 与独立卷前缀（`LC_VOLUME_PREFIX` 或 `LC_RELEASE_VOLUME_PREFIX`），`docker compose config` 核实全部 6 个数据卷（含 `campaign-redis-data`）均带独立测试前缀且不挂载生产卷。
- 独立端口段（禁止复用本地开发 `13316` / `16389` / `18081` / `16085` / `16101..16104`），独立 MySQL、Broker、`redis` 与 `campaign-redis` 容器。
- 双 Redis 物理分离：`campaign` 的 `SPRING_DATA_REDIS_HOST=campaign-redis`（`noeviction` + AOF）与通用缓存 `AI_CATALOG_REDIS_HOST=redis` / `creation` `AI_REDIS_HOST=redis` 互不混用。

---

## 4. 两份脱敏生效配置快照（`docker compose config` 实测渲染摘要）

### 4.1 快照 A：本地配置（`deploy/ai/compose.yaml`，profiles: `auth, ai`）

```yaml
name: lingcanvas-ai-v0
services:
  mysql:
    image: mysql:8.0
    command: ["--innodb-buffer-pool-size=512M", "--innodb-log-file-size=256M", "--innodb-io-capacity=2000", "--innodb-io-capacity-max=4000", "--max-connections=300"]
    ports: ["127.0.0.1:13316:3306"]
    volumes: [mysql-data:/var/lib/mysql]
  redis:
    image: redis:7.2
    ports: ["127.0.0.1:16389:6379"]
  campaign-redis:
    image: redis:7.2
    command: ["redis-server", "--appendonly", "yes", "--maxmemory", "128mb", "--maxmemory-policy", "noeviction"]
    volumes: [campaign-redis-data:/data]
  campaign:
    command: ["java", "-XX:ActiveProcessorCount=4", "-Xms64m", "-Xmx512m", "-jar", "/app.jar"]
    ports: ["127.0.0.1:16101:16101"]
    environment:
      AI_ENV: local
      AI_CAMPAIGN_DB_POOL_SIZE: "24"
      AI_CAMPAIGN_DB_WAIT_MS: "200"
      AI_CAMPAIGN_REPLAY_READS: "2"
      AI_CAMPAIGN_CONFIRM_PER_ACTIVITY: "2"
      AI_CAMPAIGN_CONFIRM_WAIT_MS: "300"
      AI_CAMPAIGN_CONFIRM_PULL_SIZE: "32"
      AI_CAMPAIGN_CONFIRM_MAX_BATCH: "32"
      AI_CAMPAIGN_CONFIRM_RETRY_BATCH: "4"
      AI_CAMPAIGN_CONFIRM_MAX_TX_ATTEMPTS: "12"
      AI_CAMPAIGN_CONFIRM_MAX_SPLIT_DEPTH: "5"
      AI_CAMPAIGN_CONFIRM_INVISIBLE_SECONDS: "15"
      AI_MQ_THREADS_CAMPAIGN_CONFIRM: "3"
      AI_MQ_THREADS_CAMPAIGN_SOLD: "1"
      AI_MQ_THREADS_CAMPAIGN_RELEASE: "1"
      AI_CAMPAIGN_OUTBOX_SENDERS: "4"
      AI_CAMPAIGN_OUTBOX_DB_OPERATIONS: "2"
      AI_CAMPAIGN_OUTBOX_BATCH: "32"
      AI_CAMPAIGN_OUTBOX_SCAN_MS: "200"
      AI_CAMPAIGN_ADMISSION_BUCKETS: "16"
      AI_CAMPAIGN_ADMISSION_MAX_QUEUED: "1024"
      AI_CAMPAIGN_MAX_HOLDS: "10000"
      AI_CAMPAIGN_PROJECTION_WORKERS: "2"
      AI_CAMPAIGN_PROJECTION_BATCH_SIZE: "64"
      SPRING_DATA_REDIS_HOST: campaign-redis
      AI_CATALOG_REDIS_HOST: redis
      AI_INTERNAL_KEY: __REDACTED__
      AI_SERVICE_PASSWORD: __REDACTED__
  order:
    command: ["java", "-XX:ActiveProcessorCount=4", "-Xms64m", "-Xmx512m", "-jar", "/app.jar"]
    ports: ["127.0.0.1:16102:16102"]
    environment:
      AI_ORDER_DB_POOL_SIZE: "16"
      AI_ORDER_OUTBOX_SENDERS: "4"
      AI_ORDER_OUTBOX_DB_OPERATIONS: "2"
      AI_MQ_THREADS_ORDER_CREATE: "16"
      SPRING_TASK_SCHEDULING_POOL_SIZE: "3"
      AI_INTERNAL_KEY: __REDACTED__
      AI_SERVICE_PASSWORD: __REDACTED__
  pay:
    command: ["java", "-XX:ActiveProcessorCount=2", "-Xms64m", "-Xmx384m", "-jar", "/app.jar"]
    ports: ["127.0.0.1:16103:16103"]
    environment:
      AI_MOCK_PAYMENT: "true"
      AI_PAYMENT_CHANNEL: MOCK
      AI_INTERNAL_KEY: __REDACTED__
      AI_SERVICE_PASSWORD: __REDACTED__
  creation:
    command: ["java", "-XX:ActiveProcessorCount=2", "-Xms64m", "-Xmx384m", "-jar", "/app.jar"]
    ports: ["127.0.0.1:16104:16104"]
    environment:
      AI_ENV: local
      AI_RECONCILIATION_ENABLED: "false"
      AI_OPS_WRITES_ENABLED: "false"
      AI_REDIS_HOST: redis
      AI_INTERNAL_KEY: __REDACTED__
      AI_SERVICE_PASSWORD: __REDACTED__
      AI_OBJECT_ACCESS_KEY: __REDACTED__
      AI_OBJECT_SECRET_KEY: __REDACTED__
volumes:
  broker-data:         { name: lingcanvas-ai-v0_broker-data }
  campaign-redis-data: { name: lingcanvas-ai-v0_campaign-redis-data }
  mysql-data:          { name: lingcanvas-ai-v0_mysql-data }
  object-data:         { name: lingcanvas-ai-v0_object-data }
  wan-receipts:        { name: lingcanvas-ai-v0_wan-receipts }
```

### 4.2 快照 B：发布示例合并配置（`compose.yaml` + `compose.production.yaml` + `production.env.example`，profiles: `auth, ai`）

```yaml
name: lingcanvas-ai-release
services:
  mysql:
    image: mysql:8.0
    command: ["--innodb-buffer-pool-size=512M", "--innodb-log-file-size=256M", "--innodb-io-capacity=2000", "--innodb-io-capacity-max=4000", "--max-connections=300"]
    ports: []
    restart: unless-stopped
  redis:
    image: redis:7.2
    ports: []
    restart: unless-stopped
  campaign-redis:
    image: redis:7.2
    command: ["redis-server", "--appendonly", "yes", "--maxmemory", "128mb", "--maxmemory-policy", "noeviction"]
    volumes: [campaign-redis-data:/data]
    restart: unless-stopped
  campaign:
    image: lingcanvas/campaign:v7.2
    read_only: true
    tmpfs: ["/tmp"]
    ports: []
    environment:
      AI_ENV: production
      AI_CAMPAIGN_DB_POOL_SIZE: "5"
      AI_CAMPAIGN_DB_WAIT_MS: "100"
      AI_CAMPAIGN_REPLAY_READS: "1"
      AI_CAMPAIGN_CONFIRM_PER_ACTIVITY: "1"
      AI_CAMPAIGN_CONFIRM_WAIT_MS: "200"
      AI_CAMPAIGN_CONFIRM_PULL_SIZE: "32"
      AI_CAMPAIGN_CONFIRM_MAX_BATCH: "32"
      AI_CAMPAIGN_CONFIRM_RETRY_BATCH: "4"
      AI_CAMPAIGN_CONFIRM_MAX_TX_ATTEMPTS: "12"
      AI_CAMPAIGN_CONFIRM_MAX_SPLIT_DEPTH: "5"
      AI_CAMPAIGN_CONFIRM_INVISIBLE_SECONDS: "15"
      AI_MQ_THREADS_CAMPAIGN_CONFIRM: "3"
      AI_MQ_THREADS_CAMPAIGN_SOLD: "1"
      AI_MQ_THREADS_CAMPAIGN_RELEASE: "1"
      AI_CAMPAIGN_OUTBOX_SENDERS: "1"
      AI_CAMPAIGN_OUTBOX_DB_OPERATIONS: "1"
      AI_CAMPAIGN_OUTBOX_BATCH: "8"
      AI_CAMPAIGN_OUTBOX_SCAN_MS: "2000"
      AI_CAMPAIGN_ADMISSION_BUCKETS: "16"
      AI_CAMPAIGN_ADMISSION_MAX_QUEUED: "1024"
      AI_CAMPAIGN_MAX_HOLDS: "10000"
      AI_CAMPAIGN_QUEUE_TEST_ENABLED: "false"
      SPRING_DATA_REDIS_HOST: campaign-redis
      AI_CATALOG_REDIS_HOST: redis
      AI_INTERNAL_KEY: __REDACTED__
      AI_SERVICE_PASSWORD: __REDACTED__
  order:
    image: lingcanvas/order:v7.2
    read_only: true
    tmpfs: ["/tmp"]
    ports: []
    environment:
      AI_ORDER_DB_POOL_SIZE: "16"
      AI_ORDER_OUTBOX_SENDERS: "1"
      AI_ORDER_OUTBOX_DB_OPERATIONS: "1"
      AI_MQ_THREADS_ORDER_CREATE: "0"   # RocketMQ PushConsumer SDK default = 20 threads
      SPRING_TASK_SCHEDULING_POOL_SIZE: "3"
      AI_INTERNAL_KEY: __REDACTED__
      AI_SERVICE_PASSWORD: __REDACTED__
  pay:
    image: lingcanvas/pay:v7.2
    read_only: true
    tmpfs: ["/tmp"]
    ports: []
    environment:
      AI_MOCK_PAYMENT: "true"
      AI_PAYMENT_CHANNEL: MOCK
      AI_INTERNAL_KEY: __REDACTED__
      AI_SERVICE_PASSWORD: __REDACTED__
  creation:
    image: lingcanvas/creation:v7.2
    command: ["-XX:ActiveProcessorCount=2", "-Xms64m", "-Xmx384m", "-jar", "/app.jar"]
    read_only: true
    tmpfs: ["/tmp"]
    ports: []
    environment:
      AI_ENV: production
      SPRING_DATASOURCE_HIKARI_MAXIMUM_POOL_SIZE: "5"
      AI_RECONCILIATION_ENABLED: "false"
      AI_OPS_WRITES_ENABLED: "false"
      AI_BATCH_ENABLED: "true"
      AI_INBOX_STREAM_ENABLED: "true"
      AI_COMMUNITY_ENABLED: "false"
      AI_COMMUNITY_RANK_ENABLED: "false"
      AI_WAN_ENABLED: "false"
      AI_REDIS_HOST: redis
      AI_INTERNAL_KEY: __REDACTED__
      AI_SERVICE_PASSWORD: __REDACTED__
      AI_OBJECT_ACCESS_KEY: __REDACTED__
      AI_OBJECT_SECRET_KEY: __REDACTED__
  web:
    image: lingcanvas/web:v7.2
    ports: ["127.0.0.1:80:80", "127.0.0.1:443:443"]
    networks: [default, public]
networks:
  default: { name: lingcanvas-ai-release_default, internal: true }
  public:  { name: lingcanvas-ai-release_public }
volumes:
  broker-data:         { name: lingcanvas-production_broker-data }
  campaign-redis-data: { name: lingcanvas-production_campaign-redis-data }
  mysql-data:          { name: lingcanvas-production_mysql-data }
  object-data:         { name: lingcanvas-production_object-data }
  wan-receipts:        { name: lingcanvas-production_wan-receipts }
```
