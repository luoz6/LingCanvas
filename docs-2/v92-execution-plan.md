# V9.2 秒杀链路整改执行计划

**当前状态**　**待外测（已完成 Pre-H 外测前审查修补）**（阶段 A～G 全部开发、9 项评审修补、本地全量功能回归，以及针对独立审查报告 [v92-preload-review.md](v92-preload-review.md) 的制品/隔离栈/压测与核账工具修补均已通过并冻结推送，见 [G02-G03 外测交接包](v92-g02-qa-handoff.md)；等待独立测试人员拉取远端版本完成 G03 真实 RocketMQ 冒烟并执行 H 阶段集中压测，收到外测报告前不宣告整改完成或性能提升）。历史数据仅供对照，A～G 与 Pre-H 未执行任何带压测试。

**执行顺序**　开发完成并通过本地功能验证 → 项目负责人推送候选版本 → 独立测试人员集中压测 → 开发按报告修补 → 测试人员复测 → 项目负责人验收。

本计划落实 [V9.2 整改与验证方案](v92-remediation-and-test-plan.md)，问题编号沿用 [V9.1 问题清单](v91-issues-summary.md)，以其第九节的核查结论为准。事务与恢复遵循 [活动库存规格](../docs/ai-v8-campaign-spec.md)。本计划细分了阶段，任务编号以本文为准，F01～F10 仍指原方案的故障场景。

## 1. 分工与完成标准

| 工作段 | 负责人 | 允许开展的工作 | 结束条件 |
|---|---|---|---|
| A～F 开发 | 开发人员 | 改代码、写测试、准备观测和压测工具。用固定数据验证逻辑 | 每项有实现、对应测试、证据及回退方式 |
| G 交付 | 开发人员整理，项目负责人推送 | 在隔离环境做功能回归，冻结版本和配置 | 测试人员可以从远端取得基准版、候选版和工具，能复现环境 |
| H 集中压测 | 独立测试人员 | 统一执行所有带目标 QPS、持续流量、容量探测及性能对照的测试 | 分场景回传原始数据、环境、差异及失败样例 |
| I 压测后修补与验收 | 开发人员修补，项目负责人推送，原测试人员复测 | 只处理报告暴露的问题，核验最终组合版本 | 每个问题有结论和证据，最终候选通过签收条件 |

**全部开发和功能验证完成、项目负责人推送后，才进入最终压测。** A～G 不跑基准压测、短时试压、长稳或调参对照。I 如需复测，由测试人员重复 H 的相应场景。推送时状态为“待外测”，收到报告前不能宣告整改完成或性能提升。

### 执行规范

- 任务表中所有空框初始为“未开始”。认领后记录负责人、状态和证据。状态依次为未开始、进行中、待验证、通过。阻塞时写明缺失条件和解除方式。只有满足该行完成条件才勾选，开发项通过仅表示功能验证完成。
- 每个变更关联任务号和问题号。建议提交标题使用 `[V9.2][B03] 限制失败子批的拆分范围`。正确性修复、性能试验、表结构变更和测试工具分别提交，保留可独立回退的版本。每个修补版本有新提交号，保留旧版报告。
- 新配置登记默认值、边界、实际生效值、切换方式和回退动作。新表或字段先做兼容迁移，验证空库、已有数据、新旧版本共存和回退读写。禁止回退时删除业务事实、去重记录或待发事件。
- 故障注入仅用于隔离测试构建。核对数据库、Broker、消费组、两个 Redis、卷名、端口和模拟支付环境。保留脱敏证据，禁止提交密钥、令牌、用户明细或本机数据卷。每次演练后恢复配置并检查遗留任务。
- 每项沿用同一记录格式，允许直接记在对应任务或评审记录中。

```text
任务号 / 问题号 / 负责人 / 状态 / 依赖
提交号 / 配置差异 / 迁移与回退步骤
验证入口 / 输入与预期 / 实际结果 / 跳过项及原因 / 证据位置
遗留问题 / 下一责任人 / 复核人
```

## 2. 开发任务清单

按 A → B → C → D → E → F → G 执行。各阶段默认依赖上一阶段通过，阶段内按编号推进。先写能暴露问题的用例，再修改实现。需要负载数据才能决定的优化留到 I，开发阶段先把观测和对照条件准备好。

### A　锁定基线，补齐测试与观测

覆盖 P1-07、P1-11、P1-12、P2-02。

| 任务 | 改动入口与动作 | 本地完成条件及交付物 |
|---|---|---|
| [x] A01 | 核对 [历史原始数据](../docs/ai-v91-loadtest-raw.json)、实际代码、依赖、配置和数据初始化方式，登记 V9.1 对照版本 | 给出可还原的基准提交或制品及配置清单。无法证明与历史版一致时标为重建基线，列出差异。此处不发压。见 [A01 基线档案](v92-a01-baseline.md) |
| [x] A02 | 修正 [CampaignReservationsTest](../lingcanvas-ai/lingcanvas-ai-campaign-service/src/test/java/com/lingcanvas/ai/campaign/CampaignReservationsTest.java) 旧的 16/4 断言。按当前页长 64 构造不足一页、满页和多页 | 显式模拟批量查单并断言调用路径，覆盖优先配额、去重、冻结、公平性。保留修改前后测试结果（另修正 `bb65c0f` 遗留的 `CampaignQueueTest` 单条 stub 与并发许可断言） |
| [x] A03 | 在 Campaign、各服务 Outbox、Order、Pay、Creation 增加分阶段计时。区分事务尝试、提交、回滚、重试、重投、补投、拆分与 ACK | 用一笔购买还原受理、确认、建单、支付、售出、发放及回执时间线。区分批耗时与单笔等待，记录样本数。业务编号只进受控明细，不作监控标签。见 `PurchaseTimelineObservabilityTest` 与 [Inspect-PurchaseTimeline.py](../scripts/ai/Inspect-PurchaseTimeline.py) |
| [x] A04 | 在隔离实例加入可控暂停点、外部终止和重启工具，准备固定 30 条的测试夹具及账本快照 | 可在提交前、提交后首次 ACK 前及部分 ACK 后分别停止进程。测试能复原注入位置与投递记录，普通发布构建无注入入口。见 `ThirtyOrderFixture`、`IsolatedFaultWorkerMain`、`FaultInjectionHarnessTest` |

### B　优先解决 T2 一批中一条失败的问题

覆盖 P0-01、P0-02、P0-03、P0-04、P1-03、P1-04、P2-01、P2-02。主要入口为 [CampaignConfirmation](../lingcanvas-ai/lingcanvas-ai-campaign-service/src/main/java/com/lingcanvas/ai/campaign/CampaignConfirmation.java)、[CampaignQueueMaintenance](../lingcanvas-ai/lingcanvas-ai-campaign-service/src/main/java/com/lingcanvas/ai/campaign/CampaignQueueMaintenance.java) 和 [LocalEvents](../lingcanvas-ai/lingcanvas-outbox-framework/src/main/java/com/lingcanvas/ai/outbox/LocalEvents.java)。

| 任务 | 实施内容 | 本地完成条件及交付物 |
|---|---|---|
| [x] B01 | 拉取上限和正常事务上限均为 32。先区分首次与重试，再按活动、代次分组。拉取侧按接收顺序，可参考消息出生时间，锁内以数据库 confirm_by 裁决 | 保持 runtime → intent 锁顺序，先核对身份和终态，再对排队项应用围栏。重建中终态可幂等完成，受围栏保护的排队项不误记已消费。单笔与批量业务结果一致 |
| [x] B02 | 去重、库存、配额、预占、流水、凭证、投影、Outbox 和名额归还留在同一事务。按事件号维护 JDBC 结果映射 | 真实 MySQL 和项目驱动验证全新、全重复、混合、逆序重叠（`LocalEventsBatchClaimTest`）。对返回长度异常、未知计数或无法证明重复的零行结果回滚核实。已消费却仍排队告警并隔离。保持现有 JDBC 驱动配置 |
| [x] B03 | 按方案第 4.2 节区分业务拒绝、约束冲突、锁冲突和结果未知。只有确认回滚、数据库健康且能归因到单条数据时才拆失败组 | 32 条最多拆 5 层，每个原始组共享 12 次事务尝试预算（含子批、降级和锁重试）。锁冲突最多 3 次总尝试，释放许可后 15～60ms 随机退避。验证提交异常不盲拆、约束异常不一律拆、共享故障不放大（`ConfirmationFailureClassifier` + `CampaignConfirmationFaultIsolationTest`） |
| [x] B04 | Broker 投递次数大于 1 或标明补投、重放（`ai.delivery.source=replay`）的项独立分组，上限初设 4，可降至 1。保留原事件号，协调新旧投递。追踪 15 秒不可见窗口与受理后 30 秒确认截止时间 | 预算不足停止开新事务，只 ACK 已提交或可靠隔离项。已提交后 ACK 失败不重做，未解决项留待重投或到期裁决。验证补投标识、部分 ACK、续期失败和新单持续进入时的公平性 |
| [x] B05 | 按方案第 4.4 节新增消费异常表（`39-campaign-confirm-quarantine.sql`）、兼容迁移和状态审计。消费组与可信事件键或消息摘要键联合唯一。联动 `replayConfirmation`、消费端和 [Replay-Outbox](../scripts/ai/Replay-Outbox.ps1) | 可靠 `ISOLATED` 落库后才可按异常完成 ACK（`OPEN` 与落库失败均不 ACK）。隔离事件停止自动补投，人工重放 `ISOLATED → REPLAY_PENDING → RESOLVED` 期间防重复安排，到期裁决不受阻。未验证事件号写入 `message:*` 不封禁正常事件。交付 F01～F05 证据 |

**B 阶段验收示例**　30 条中第 17 条过期时，直接裁决该条。若在事务执行中才发现第 17 条数据异常，首个 30 条事务可能整体回滚。此时记录首次受牵连的 29 条，随后只拆失败部分。在依赖健康且期限充足时，另外 29 条各成功一次。已提交子批即使再次收到消息，也不能再次扣库。整库失联时停止拆分，保留恢复证据。

### C　修复入口重放和 Redis 恢复

覆盖 P1-01、P1-02、P1-10。入口为 [PurchaseController](../lingcanvas-ai/lingcanvas-ai-campaign-service/src/main/java/com/lingcanvas/ai/campaign/PurchaseController.java)、准入与释放 Lua、guard 仲裁和重建逻辑。

| 任务 | 实施内容 | 本地完成条件及交付物 |
|---|---|---|
| [x] C01 | 保留开放态快速准入、T1 唯一键及原有预算。对明确重放、冲突和提交不明做有界核验。同键合并（`PurchaseReplay.verifyAfterRollback` 补齐 `verifyInFlight` 合并与缓存命中），普通限流、售罄和其他准入拒绝不追加通用主库查询 | 保留旧测试，另测开放态 REDIS_MQ（`EntryReplayAndRedisRecoveryTest`）。全新键 BUSY、SOLD_OUT、queueFull 新增幂等核验 SQL 为零。查到持久记录后同摘要回原号、异摘要报冲突，未提交临时占位保 503 不误判最终 409。分开计数重放核验、主动查单与事务内冲突 |
| [x] C02 | 联改 `CampaignQueueTasks`、`campaign-queue-result.lua`、`campaign-queue-reserve.lua` 与 `campaign-queue-rebuild.lua` 的释放、重入及健康检查规则。已受理持久释放标记 `persistent=true` 并保留当前代 `requests[user:request]`，无主 `ABORTED` 占位条件删除自身映射。核对 guard、双 Redis、围栏和重建，更新 [V8 规格](../docs/ai-v8-campaign-spec.md) | F06、F07 通过。验证重复释放只回补一次、旧投影不删新绑定、原键重试（含缓存过期与售罄后）、新键重购、无主不允许冒充已受理和旧格式兼容。重建仍仅恢复 `RESERVED`/`SOLD`，历史已受理结果可查。登记 `ai.campaign.redis.{holds,requests,users,released.mappings,pending}.max` 内存观测项 |
| [x] C03 | 在 [CreditsView](../lingcanvas-web/src/views/CreditsView.vue#L518) 修正未知结果（`verifyBeforeRetry=true`）后的原键重试、待查记录清理及调价换键逻辑 | 新增 [uncertainPurchaseRetry.spec.ts](../lingcanvas-web/src/__tests__/uncertainPurchaseRetry.spec.ts)（3/3）及全量前端 17/17（118/118）测试与 `vue-tsc` 通过。验证丢响应 → 预查 404 → 重试遇售罄或调价均保留待查记录、原键与核对入口并有界退避，原购买稍后可查；首次明确拒绝保持原行为 |

### D　分开首次绑单与终态复查

覆盖 P1-05、P1-06、P2-01。入口为 [ReservationRecovery](../lingcanvas-ai/lingcanvas-ai-campaign-service/src/main/java/com/lingcanvas/ai/campaign/ReservationRecovery.java) 和 [OrderController](../lingcanvas-ai/lingcanvas-ai-order-service/src/main/java/com/lingcanvas/ai/order/OrderController.java)。

| 任务 | 实施内容 | 本地完成条件及交付物 |
|---|---|---|
| [x] D01 | 先在 Order 新增内部 `/internal/orders/batch-lookup-v2` 和 `Trade.BatchOrderItem`，查出 `user_id`。再切换 `CampaignOrders.lookupBatchV2`。保留原 `/internal/orders/batch-lookup` 及 `OrderView`。校验用户、购买号、预占、金额、算力、配额和已有订单号 | 区分显式 `NOT_FOUND`、缺项、重复、归属不符（`ORDER_OWNER_MISMATCH`）和调用失败。错误归属不绑定，超时不释放。`OrderBatchLookupV2Test`(2/2)、`CampaignOrdersBatchV2ProtocolTest`(3/3)、`ReservationRecoveryStageDTest` 验证新旧版本组合（404/405/501 受限单查回退）与单批配额/绑单结果一致 |
| [x] D02 | 保留 64 条批量。新增幂等覆盖索引 [40-reservation-recovery-kind-index.sql](../sql/ai/40-reservation-recovery-kind-index.sql)（`recovery_kind` 虚拟列），终态待核实、普通未绑、已绑复查按 25%(16) / 50%(32) / 25%(16) 分配并可借用空余。按方案第 6 节在 `SET` 内按 `claimedUntil` 条件改期、不将其作为首次绑单 `WHERE` 条件，`bindBatch` 加 `FORCE INDEX (PRIMARY)` 与 `FOR UPDATE OF r` 防锁放大，补齐 `campaign_user_quota` 锁校验、零/未知计数核查及 `next_check_at IS NULL` 自动修复告警 | 未绑优先且三类均能推进；真实 MySQL 8.0 `EXPLAIN` 确认三类均走 `ix_reservation_recovery_kind` 覆盖索引且无 filesort；多实例跳过全部 64 条或部分 20 条已锁行后可继续取数绑定并记录重叠率指标；事件先到、绑定先到、终态先落库并发测试通过 |
| [x] D03 | 在 `ReservationRecovery` 注入可选 `Clock`（生产仍用 MySQL `UTC_TIMESTAMP(3)` 防时钟偏移，测试可用可控时钟）验证待支付、关单中和漏消息。`PENDING_PAYMENT` 按 `min(now+5m, expire_at+30s) + jitter(0..15s)` 调度、逾期后 `30s→60s→120s→300s` 有界退避；`CLOSING` 按 `30s + jitter(0..10s)`、过 `expire_at+2m` 后 `30s→60s→120s` 有界退避并限频告警 | F08 全部通过（漏 `PAID`/漏 `CLOSED` 均由已绑复查兜底收敛并置 `next_check_at=NULL`）。按类别输出存量（`stock.by_kind`）、到期量（`due.by_kind`）、最老逾期（`overdue.seconds.by_kind`）、RPC 数、扫描周期、波次、多实例跳过率与重试量。提供容量计算表 [v92-d03-recovery-capacity.md](v92-d03-recovery-capacity.md)，实测数据留给 H 填写 |

### E　支付、履约、数据库与部署核验

覆盖 P1-03、P1-07、P1-08、P1-09、P1-12。

| 任务 | 实施内容 | 本地完成条件及交付物 |
|---|---|---|
| [x] E01 | 复用支付幂等、`GrantRecovery`、`OrderExpiry` 和 `CampaignStockAudit`。扩展只读 `ReconciliationOrders`/`ReconciliationReservations`、Campaign `/internal/reconciliation/{reservations,campaigns/{id}/audit}` 及默认关闭的 `ReconciliationScanner`（覆盖支付单、订单、预占、库存流水和算力账本）；在 `OrderEvents.confirm` 与 `ReconciliationFacts` 中记录 `PAYMENT_AFTER_CLOSE` 渠道交易号、金额、证据与处置状态（`PENDING_RECEIPT_VERIFICATION` / `NO_REOPEN_NO_AUTO_REFUND`） | F09 通过（`PaymentAndCloseF09Test` 2/2、`ReconciliationStageETest` 1/1、`PaymentConcurrencyTest` 6/6、`OrderExpiryTest` 14/14、`ReconciliationTest` 5/5）。对账默认关闭且区分 5 分钟传播中（隐藏 `pending=true`）与超时差异/硬冲突（可见 `OPEN`/`MANUAL`）；重复通知不多发、迟到款不重开已释放订单；沿用模拟支付、不执行真实退款 |
| [x] E02 | 在 `OutboxBacklogMetrics`、`OutboxRelay`、`OutboxConfiguration` 按受限 `service` 与 `topic` 采集到期可投量、最老年龄、发送等待（`send.wait`）、认领年龄（`claim.age.topic`）、未来定时排除项（`scheduled.future.count`）与 Broker 延时待交量（`broker_delay.pending.count`）；修正 `TradeMessages` 对延迟消息消费年龄按 `deliveryTimestamp` 计算；在 `OrderExpiry.expire` 增加 `ai.order.stage{stage=expire}` 计时；新增只读采样脚本 [Sample-DbLocksAndOutbox.py](../scripts/ai/Sample-DbLocksAndOutbox.py) | `OutboxMetricsStageETest`（1/1）及真实 MySQL 8.0 实测采样均验证未来定时消息（`next_send_at > now`）绝不误计入到期积压；可独立识别 EXPIRE、PAID、关单、发放与售出耗时，以及队列桶、库存、配额、凭证和 Outbox 五类锁等待、索引、阻塞 SQL 与 T1/T2 阶段（明确标注轮询遗漏短等待的局限及全局行锁计数增量） |
| [x] E03 | 比对 [本地配置](../deploy/ai/compose.yaml)、[发布覆盖](../deploy/ai/compose.production.yaml) 与 [发布示例](../deploy/ai/production.env.example)，将无效参数 `AI_MQ_THREADS_CAMPAIGN_CONFIRM` 接入 `CampaignConfirmation` `SimpleConsumer` 工作线程池，在 `RocketTransport`/`OutboxRelay`/`CampaignConfirmation`/`TradeConfiguration` 增加脱敏启动生效参数日志，修复发布合并时 `campaign-redis-data` 卷前缀漏覆盖问题，透传 B 阶段确认分档环境变量 | 输出两份经 `docker compose config` 实测渲染的脱敏生效配置与参数审计报告 [v92-e03-config-audit.md](v92-e03-config-audit.md)；标注 `AI_MQ_THREADS_ORDER_CREATE=0` 为 SDK 默认 20 线程并显式补齐 `AI_ORDER_DB_POOL_SIZE=16`；`StageEConfigAndF10InterleavingTest`（2/2）完成配置绑定与 F10 两场活动（REDIS_MQ + MYSQL）叠加普通购买/查单/关单交错隔离验证 |

**留待数据决定的事项**　Order 发送排队、库存行或队列桶锁竞争都需要 H 的分段证据。此阶段不默认增加发送器、扩桶、改 JDBC 参数或收小正常批次。若证据成立，在 I 单项改动并交回测试人员做对照。

### F　准备压测工具，开发期只验证工具逻辑

覆盖 P1-04、P1-06、P1-11、P1-12。保留 [Test-CampaignLoad.py](../scripts/ai/Test-CampaignLoad.py) 旧入口。下列扩展均为待开发能力。

| 任务 | 实施内容 | 本地完成条件及交付物 |
|---|---|---|
| [x] F11 | 保留原口径，新增按时间分段生成、流式写入、分段核账、独立查单与支付取消调度。自然到期单单独断言（见 [campaign_load_engine.py](../scripts/ai/campaign_load_engine.py) 与 [Test-CampaignLoad.py](../scripts/ai/Test-CampaignLoad.py)） | 用模拟时钟、固定响应和离线样本验证分段无重漏、计划数与实发数可核对、比例可复现、异常可追踪。无需向服务发压 |
| [x] F12 | 准备独立测试栈、固定种子和轮间复位工具（[Prepare-LoadTestStack.py](../scripts/ai/Prepare-LoadTestStack.py)）。按整改方案第 3.1 节检查实际挂载、历史订单、复查、未来定时事件、Broker 进度与两套 Redis 残留。准备负载清单、容量预算与结果汇总（[Summarize-LoadPairs.py](../scripts/ai/Summarize-LoadPairs.py)） | 离线验证有污染时拒绝开始、超出能力时报错。用固定样本校验历史口径、配对差、中位数和四分位数。缺值不计零，无样本不报 P99 |
| [x] F13 | 准备基准 A（`ea16206`）、候选 B、仅带 B 阶段故障隔离的对照版（`fdd42f7`）及各事务档位（`32/24/16/8/4/1`）的构建或切换说明（见 [v92-f13-build-and-switch-playbook.md](v92-f13-build-and-switch-playbook.md)） | 每个版本可定位提交与制品。能核验生效参数、恢复原配置。记录观测开销的对照方法，不以关闭正确性保护作为提速选项 |

**工具和容量前提**　现有脚本单轮最多 30,000 个请求，实时查单上限 100 QPS，实时终态探针只有一笔支付和一笔取消。`--lookup-qps 200` 只控制事后回查。实时 200 QPS 与 30 分钟场景依赖 F11、F12。默认单活动占位上限 10,000，释放后仍保留哈希记录。长稳前核算用户数、库存、占位、重建时内存峰值和存储。默认容量保护与提高测试容量、轮换活动分开出报告，禁止把多场累计当成单场持续能力。

## 3. G　功能回归、冻结和推送

### G01　开发侧故障验收表

以下为原方案第 9.1 节的场景编号，和 F11～F13 工具任务分开。每行保留输入、注入点、实际状态、逐笔账本和恢复记录。左列验证使用固定样本和可控时序，右列所有带负载的验证统一留到 H。

| 场景 | 开发侧必须通过的功能验证 | 独立测试人员在 H 补验 |
|---|---|---|
| [x] F01 | 30 条中的第 1、17、30 条分别注入过期、快照异常、单条 SQL 异常。另测 32 条含 4 条坏数据，压低预算强制退出，核对已提交和未确认清单（`CampaignConfirmationFaultIsolationTest` 17/17 通过，见 [交接包](v92-g02-qa-handoff.md#2-g01-开发侧故障场景验收证据表f01f10)） | 各档牵连数、额外尝试、预算耗尽率与恢复时间。坏条重投不得再次拖累首次投递组 |
| [x] F02 | 提交前、提交后首次 ACK 前、部分 ACK 后实际终止并重启进程，核对回滚与去重（`FaultInjectionHarnessTest` 4/4 真实 OS `Process.destroyForcibly()` 通过） | 在途积压、重投峰值及排空 |
| [x] F03 | 双实例逆序处理重叠事件，强制不可见窗口超时与续期失败，无重复业务效果（`LocalEventsBatchClaimTest` 3/3 + `CampaignConfirmationFaultIsolationTest` 通过） | 收到至 ACK 的 P99、最大值和超窗比例 |
| [x] F04 | 连接中断、死锁、提交响应丢失、全库超时，无递归放大或错误 ACK（`CampaignConfirmationFaultIsolationTest` 含互不重叠共享故障与断连/死锁/丢响应通过） | 恢复曲线、重试上限及其他活动影响 |
| [x] F05 | 坏消息、旧代终态、跨代排队、重复用户和未知更新计数均有明确处理（`CampaignConfirmationFaultIsolationTest` + `CampaignQueueTest` 44/44 含 `REPLAY_PENDING` 完整状态闭环通过） | 异常隔离、死信与扫描补投是否放大 |
| [x] F06 | Lua 后 T1 前宕机、提交后丢响应、无主与持久释放、缓存过期、跨活动同键和提前拒绝。验证原号查回与冲突边界（`EntryReplayAndRedisRecoveryTest` 3/3 + `CampaignQueueTest` + `PurchaseReplayTest` + `uncertainPurchaseRetry.spec.ts` 3/3 通过） | 普通售罄和限流新增核验 SQL 为零。另报真实重放核验、主动查单、拒绝分布与 P99 |
| [x] F07 | 两个 Redis 分别重启、延迟、内存不足，模拟活动数据丢失与新旧实例接管（`EntryReplayAndRedisRecoveryTest` + `CampaignQueueTest` 含监控采样故障不暂停活动通过） | 重建耗时、内存峰值、保护性拒绝和恢复后核账 |
| [x] F08 | 漏售出或关单事件、查单超时与归属错误。分别让事件先到、绑定先到、终态先落库，验证不漏绑、不覆盖提前复查、不误释放（`ReservationRecoveryStageDTest` 6/6 + `OrderBatchLookupV2Test` 2/2 + `CampaignOrdersBatchV2ProtocolTest` 3/3 + `CampaignReservationsTest` 18/18 通过） | 三类扫描能力、最老逾期及漏消息恢复延迟 |
| [x] F09 | 重复通知、重复发放、取消与支付竞争、关单后迟到支付，核对金额和流水（`PaymentAndCloseF09Test` 2/2 + `PaymentConcurrencyTest` 6/6 + `OrderExpiryTest` 14/14 + `ReconciliationStageETest` 3/3 + `ReconciliationTest` 5/5 含防拆箱 NPE 与跨系统关联互换检出通过） | 支付、售出、发放、回执的分段延迟与集中关单 |
| [x] F10 | 两场活动和普通购买、查单、关单按固定顺序交错，验证互不串单（`StageEConfigAndF10InterleavingTest` 2/2 + `PurchaseTimelineObservabilityTest` 1/1 + `OutboxMetricsStageETest` 1/1 通过） | 多场抢购时与无抢购对照，检查普通业务与健康场次是否持续等待 |

### G02　回归与交接清单

- [x] 运行受影响模块单元测试，依照 [本地运行手册](../docs/ai-v0-runbook.md) 在独立环境显式启用外部集成用例。核实真实 MySQL、Redis 和 RocketMQ 用例的执行数与跳过数。普通 Maven 构建通过不能代替集成结果（后端 7 模块实跑 361 条全通过，含 `CatalogRedisTest` 8/8 真实 Redis `16389` 与 `GrantConcurrencyTest` 1/1 真实 MySQL `13316`；前端 118/118 + `vue-tsc` 0 错；Python 13/13；显式披露跳过 5 条：`tenThousandUsersCompeteForOneThousandUnits` 1 条属 H 压测、`InfrastructureTest` 4 条需完整 RocketMQ `18081` 栈转交 G03 QA 冒烟，详见 [v92-g02-qa-handoff.md](v92-g02-qa-handoff.md#3-g02-全量回归精确统计执行数与跳过数透明披露)）。
- [x] 按适用范围复用 [Schema](../scripts/ai/Test-Schema.ps1)、[Trade](../scripts/ai/Test-Trade.ps1)、[DeadLetter](../scripts/ai/Test-DeadLetter.ps1)、[OutboxFailure](../scripts/ai/Test-OutboxFailure.ps1)、[CampaignAdmission](../scripts/ai/Test-CampaignAdmission.ps1) 的功能用例。记录执行参数、结果和清理情况，带压部分统一交给 H（`Test-Schema.ps1` 全部 7 项 SQL 约束在真实 MySQL 8.0 双跑 `01..41` 后 7/7 通过，`Test-CampaignAdmission.ps1` Lua 突发/补给/隔离在真实 Redis 7.4.10 通过且容器自动销毁；需 PowerShell 7.2 与完整 Compose/RocketMQ 栈的 `Test-Trade`/`Test-DeadLetter`/`Test-OutboxFailure` 已登记为 G03 QA 冒烟项）。
- [x] 核对 A～F、G01 和迁移回退演练。未通过或跳过的必测项列为阻塞，补齐后再冻结。保留测试记录与脱敏证据索引（`39`、`40`、`41` 均在真实 MySQL 8.0 双跑幂等通过；所有发布 JAR 经 `jar tf` 审查零故障注入类；修复了 `EntryReplayAndRedisRecoveryTest` 与 `CampaignReservationsTest` 两处测试对齐问题并重跑全绿）。
- [x] 整理远端可获取的版本清单、构建步骤、数据库迁移、配置、初始化数据、脚本依赖、逐场命令、预期输出、故障恢复步骤和回传位置。检查未跟踪文件，避免工具或基准资料只存在开发机（见 [v92-g02-qa-handoff.md](v92-g02-qa-handoff.md)，已核实 `git status -s` 无未跟踪交付物）。
- [x] 附上两套配置的差异和严格落盘实测值、实例资源、网关限额、时间同步方式、预热与轮间复位步骤。标出普通候选构建和专用故障构建，正常性能对照使用普通构建（见 [v92-g02-qa-handoff.md](v92-g02-qa-handoff.md#4-环境依赖迁移回退与双套配置核验) 与 [v92-e03-config-audit.md](v92-e03-config-audit.md)）。

### G03　推送与接收

- [x] 确认交付清单后按阶段合并一次性推送至远端 `origin/main`（由用户明确授权阶段结束后统一推送），登记远端版本号：基准 A = `ea16206`、Control B-only = `fdd42f7`、候选 B 代码基线 = `839f082`（含阶段 G 冻结文档提交即 `origin/main` 最新 `HEAD`）、压测工具 = `f9063f3`（及 `HEAD`）、专用故障测试构建 = `839f082` 测试类路径（零泄漏入发布包）。
- [ ] 独立测试人员按清单从干净目录获取版本，完成环境核对和功能冒烟（含 `InfrastructureTest` 4 条与 PS 7.2 端到端冒烟脚本），回填接收人及配置快照（[v92-g02-qa-handoff.md](v92-g02-qa-handoff.md#54-g03-接收回执由独立测试人员在完成冒烟后填写)）。如缺脚本、制品或环境不等价，退回 G02 补齐。

## 4. H　最终集中压测，仅由独立测试人员执行

**进入条件**　G03 完成。以下计划按顺序执行，使用相同机器、资源配额、严格落盘、预热、初始库存与等价数据状态。A、B 每轮之间均按方案第 3.1 节使用全新隔离栈或离线还原一致快照，留存种子、挂载和预热后检查结果。脚本退出不会清理历史交易与定时任务。先导出证据再停用上轮栈。污染时整对重跑，禁止在共享环境清库。每项实验只改一个变量，记录实际生效配置。异常注入和正常基准分轮执行。

| 任务 | 场景与顺序 | 需要回传的结果 |
|---|---|---|
| [ ] H01 | 原版 A 各档先做至少 5 对 A/A。选定里程碑版按下表逐档交替 AB、BA，每档至少 5 对 | 每轮原始 JSON、实际流量、配对顺序与差值、统计摘要、最差轮和异常说明。比较监控开销 |
| [ ] H02 | 固定拉取 32，对照原版、仅故障隔离版和组合版。事务上限 32、24、16、8 各做 2～3 轮快筛，4 和 1 仅诊断。复现第 17 条异常、预算耗尽与提交边界 | 逐档成功提交数、批量分布、锁等待、首次与再次牵连数、恢复用时及正常路径四项指标。快筛不可用于签收或宣称提速 |
| [ ] H03 | 分开测少库存、售罄、队列满、实时查单、多场并发、普通业务和默认 10,000 占位边界。区分事后查单与实时 100、扩展后 200 QPS | 实发量、限流原因、主库读取、连接占用、占位和内存。登录、套餐、购买、算力业务与无抢购对照 |
| [ ] H04 | 在隔离栈依次复验 F01～F10，另测 Broker 短时中断。每次只注入一种故障，核账恢复后再继续 | 故障开始与解除时间、异常前后快照、重投、隔离、补偿、最终逐笔去向及仍需处理的异常 |
| [ ] H05 | 容量核验后先做 100 QPS × 180 秒，再做 100、150 QPS 各 30 分钟，分别计划 18 万、27 万请求。先不主动支付，再按建单数分配 60% 模拟支付、20% 主动取消、20% 自然到期 | 每档实际动作比例与支付样本数、各阶段延迟、积压曲线及对账。另测短时突发后的集中到期。最后一笔建单后至少再观察 15 分钟，继续等补偿与核账收敛 |
| [ ] H06 | 本地配置与发布示例分组复验基准、混合及恢复场景。冻结入选配置，最终组合版按 H01 的正式配对要求直接对照原版。仅环境、场景、版本与配置全部相同的有效轮次可复用 | 分配置给出通过、失败或未定。外部报告列出所有问题与证据，转入 I，不自动发布 |

### 历史参照与判定

以下为 V9.1 单轮记录。历史峰值不代表固定上限，验收以同环境重跑为准。原版明显偏离历史时先核查版本、资源与流量。

| 目标 QPS × 30 秒 | 线程 | 有效成单吞吐 | 按计划受理率 | 建单 P99 | 排空 |
|---|---:|---:|---:|---:|---:|
| 100 | 64 | 96.60 单/秒 | 97.77% | 1,265 ms | 0.32 秒 |
| 150 | 96 | 146.08 单/秒 | 99.64% | 1,031 ms | 0.41 秒 |
| 200 | 128 | 154.98 单/秒 | 79.65% | 1,332 ms | 0.35 秒 |

1. **统一口径**。吞吐用最终建单数除以发压开始至建单排空的秒数。受理率分别按计划数、实发数计算。建单 P99 从凭证受理算至订单写入，另报客户端发起至可支付耗时。按同一笔记录算分段延迟，不相减两个 P99。
2. **逐档防退化**。统计每对 B 相对 A 的吞吐、建单 P99 和排空时间变化率，受理率用百分点差，再分别取配对中位数。目标为吞吐和受理率持平或提高，P99 和排空持平或缩短。正常基准准入 503 为零，不新增无法解释的重试与重投。各档分别判定。
3. **处理波动**。按整改方案第 9.4 节报告 A/A 绝对配对差的中位数、Q1、Q3、IQR 与最大值。负向中位差的绝对值超过同指标 Q3 时暂停推广并定位，其余负向结果追加至少 5 对。Q3 只是复测参考。持续退化必须修补或回退，方向不稳定标为未定。改善可重复且超出 Q3、其他关键指标无退步才记为提升。严禁少发请求、增加拒绝、放宽时限、降低落盘强度或挤占其他业务。
4. **混合与恢复**。沿用原方案建议目标，每档至少 1,000 笔支付样本，订单 PAID 至算力入账 P99 暂定不超过 3 秒。末段连续三个 5 分钟窗口无持续净积压，最老未绑单年龄低于 30 秒，无积压触发的暂停。遗漏终态应在下次计划核验加一个实测扫描周期内发现。关单高峰后队列回落。样本不足单列，不能据单笔探针判断整体延迟。
5. **逐笔核账**。每个受理结果可查。按活动核对总库存等于可用库存加 RESERVED 数和 SOLD 数，可用库存等于初始库存减 RESERVE 流水数加 RELEASE 流水数。单笔 SELL 与 RELEASE 合计至多一次。按购买号核对预占、建单、金额、用户、售出、发放和回执。拒绝无有效订单，成功履约仅发放一次。Redis 在途占位和投影单列，收敛后核对最终值。

### 每轮结果回传模板

```text
轮次 / 场景号 / 快筛或正式对照 / 配对号与顺序 / 执行人 / UTC 起止 / 结果与证据位置
服务与脚本版本 / 制品 / 命令与随机种子 / 环境配置快照 / 初始数据 / 轮间复位
计划 / 实发 / 未发 / 202 / 最终建单 / 排队拒绝 / 429 分因 / 503 / 其他错误 / 未知
吞吐 / 两种受理率 / 建单 P99 / 排空 / 客户端可支付 P99 / 支付样本与各段分位数
首次与重试批大小 / 尝试与提交 / 回滚牵连 / 预算耗尽 / 锁等待 / ACK / 发送重试 / 重投 / 扫描补投
资源曲线 / 各队列最老年龄 / 恢复扫描 / 普通业务对照 / 终态收敛与逐笔对账
故障时间与恢复点 / 失败购买号及事件号（脱敏） / 复现步骤 / 原始 JSON、日志与快照
```

## 5. I　收到压测报告后修补、复测和签收

| 任务 | 责任与动作 | 完成条件 |
|---|---|---|
| [ ] I01 | 开发逐项核对 H 报告，登记问题号、影响版本、复现条件、责任人、证据和预期修复结果 | 缺数据退回对应 H 任务补测。有效问题进入 I02。若无问题，附证据登记无需修补，直接核对 I04 |
| [ ] I02 | 先补失败用例，再做最小范围修补或回退。一次只改变一个因素。记录修补前后差异，重跑受影响功能和账本测试 | 每项关联修补提交、回退方式和本地结果。项目负责人按 G02、G03 更新制品并推送，禁止沿用旧版成绩 |
| [ ] I03 | 原测试人员先按原条件复现与复测，再执行下表要求的关联场景。最终修补组合重跑 H01 和 H06 的相关配置验收 | 以最终提交号关联新旧轮次。仍失败回 I01。没有实际改动时引用 H 的原始证据，不重复制造版本 |
| [ ] I04 | 项目负责人核对功能、正确性、性能、恢复、配置和回退证据，登记签收版本及结论 | 所有必测项有结论，阻塞项清零，未定项完成补测，逐笔差异闭合。签收后才可另行安排灰度 |

| 报告中的问题 | 优先处理方式 | 必须追加的复测 |
|---|---|---|
| 超卖、重复扣减或发放、串单、无法解释的库存差异 | 立即暂停受影响活动新增，保留查询和核账，隔离异常写入，保存消息及账本。禁止清队列或重置库存 | 原故障、相关 F 场景、混合全链路与逐笔核账 |
| 整批反复回滚、ACK 超窗、补投放大或恢复积压 | 按首个失败点区分数据、依赖、投递与扫描，修正重试预算或调度 | H02、H04 和 H05 中受影响的长稳场景 |
| 成单退化、售罄查库过多或数据库锁等待上升 | 先检查等价流量与资源。按阻塞 SQL 决定缩短持锁、合并桶更新或减少往返。保留正确性保护 | H01～H03，涉及扫描或后台容量时加 H05 |
| 支付履约延迟或其他业务饥饿 | 按阶段定位。只有 PAID 发送排队证据成立才试投递配额隔离，固定发送资源总量并保留 EXPIRE 最低能力 | 无抢购对照、混合支付、集中关单、普通业务及两套配置 |
| 工具漏发、样本不足、配置不等价 | 修复工具或还原环境，标记受影响轮次无效并保留原始记录 | 用相同工具和配置重跑受影响的 A、B 两侧 |

**回退要求**　保留已验证的正确性修复。回退事务参数前等待在途事务结束并核实未 ACK 消息，恢复旧调度时检查已延后的复查时间，恢复旧投递策略时保留租约和待发事件。不得切换已开场活动的扣库模式。若无法安全独立回退，暂停候选版本发布。

## 6. 阶段执行记录

### 阶段 A（A01～A04）

```text
任务号 / 问题号 / 负责人 / 状态 / 依赖
A01 / P1-11、P1-12 / 开发 / 通过 / 无
提交号 / 配置差异 / 迁移与回退步骤
基线提交 ea16206（重建基线 Benchmark A，相对 bb65c0f 在交易链路无代码差异，仅含目录缓存与模板种子，AI_CATALOG_CACHE_ENABLED=false 时与 V9.1 交易路径等价）/ 无迁移，纯文档档案可随时回退
验证入口 / 输入与预期 / 实际结果 / 跳过项及原因 / 证据位置
git diff bb65c0f..ea16206 + pom.xml + compose.yaml + production.env.example / 登记可还原基线、依赖版本、两套配置矩阵与 SQL 初始化清单 / 完成核对并归档 / 未执行压测（按规范留至 H）/ docs-2/v92-a01-baseline.md
遗留问题 / 下一责任人 / 复核人
无 / 开发（阶段 B）/ 项目负责人
```

```text
任务号 / 问题号 / 负责人 / 状态 / 依赖
A02 / P1-11 / 开发 / 通过 / A01
提交号 / 配置差异 / 迁移与回退步骤
Stage A 提交 / 无配置变更 / 仅测试代码变更，可直接 git revert
验证入口 / 输入与预期 / 实际结果 / 跳过项及原因 / 证据位置
独立 Docker MySQL 8.0 运行 CampaignReservationsTest（修改前与修改后）及 CampaignQueueTest / 修改前预期复现 16/4 失败；修改后覆盖不足一页(24)、满页(64)、超页(90 含重叠去重与 16/48 公平配额)、冻结与多页(140=64+64+12 显式批量查单且单查为 0) / 修改前: Tests run: 17, Failures: 1 (unboundTerminalEvidenceGetsCapacityWithoutDisplacingOrdinaryRecovery:126 expected:<16> but was:<24>), Skipped: 1；修改后: Tests run: 19, Failures: 0, Errors: 0, Skipped: 1；另修复 bb65c0f 遗留的 CampaignQueueTest#temporaryDatabaseBudgetFailureAfterClaimLeavesTheActivityOpen（redisSpy.applyBatch + 单许可预算）43/43 通过 / 跳过 tenThousandUsersCompeteForOneThousandUnits（需 AI_CAMPAIGN_LOAD_TEST=true，属压测项）/ CampaignReservationsTest.java、CampaignQueueTest.java
遗留问题 / 下一责任人 / 复核人
无 / 开发（阶段 B）/ 项目负责人
```

```text
任务号 / 问题号 / 负责人 / 状态 / 依赖
A03 / P1-07、P1-12、P2-02 / 开发 / 通过 / A01
提交号 / 配置差异 / 迁移与回退步骤
Stage A 提交 / order、pay、creation 的 application.yml 开放 health,metrics（与 campaign 一致）；新增只读 Micrometer 指标与 OutboxBacklogMetrics 定时采样 / 无库表迁移，纯观测改动可独立回退
验证入口 / 输入与预期 / 实际结果 / 跳过项及原因 / 证据位置
真实 MySQL 8.0 + Redis 运行 PurchaseTimelineObservabilityTest、OutboxRelayTest(19/19)、TradeMessagesTest(11/11)、OrderExpiryTest(14/14)、PaymentLookupTest(3/3)、PaymentConcurrencyTest(6/6) 及 py_compile scripts/ai/Inspect-PurchaseTimeline.py / 单笔购买全链路四库时间线有序可还原，区分 batch 事务耗时(count=1)与单笔等待(count=2)，未来定时 PENDING 不计入积压，所有监控标签零业务编号 / 全部通过（TIMELINE sampleCount=1 acceptToFulfillMs=270 batchTxCount=1 orderWaitCount=2；Outbox 未来定时排除通过；高基数标签校验通过）/ CatalogRedisTest(6) 与 GrantConcurrencyTest(1) 需各自独立环境开关；未做监控开销压测对照（留至 H01）/ PurchaseTimelineObservabilityTest.java、OutboxBacklogMetrics.java、Inspect-PurchaseTimeline.py
遗留问题 / 下一责任人 / 复核人
无 / 开发（阶段 B）/ 项目负责人
```

```text
任务号 / 问题号 / 负责人 / 状态 / 依赖
A04 / P1-11、P2-02 / 开发 / 通过 / A01、A03
提交号 / 配置差异 / 迁移与回退步骤
Stage A 提交 / CampaignConfirmation 仅增加包级 ConfirmationHook(默认 NOOP，生产 @Autowired 构造不注入)与 MessageChannel 适配；全部注入工具与独立子进程入口位于 src/test/java / 无配置和库表变更，可直接回退
验证入口 / 输入与预期 / 实际结果 / 跳过项及原因 / 证据位置
真实 MySQL 8.0 + Redis 运行 FaultInjectionHarnessTest（独立 OS 子 JVM ProcessBuilder + destroyForcibly() 强制终止 + 重启）及 mvn package release JAR 审查 / 30 单 REDIS_MQ 夹具在 BEFORE_COMMIT(回滚 30)、AFTER_COMMIT_BEFORE_ACK(全提交 0 ACK 重投去重)、AFTER_PARTIAL_ACK(10 ACK / 20 未 ACK 重投去重) 三点强制杀进程并重启后账本守恒、投递日志与注入点 JSON 完整；发布包零注入类 / FaultInjectionHarnessTest 4/4 通过；jar tf lingcanvas-ai-campaign-service-0.0.1-SNAPSHOT.jar 零匹配 FaultInjection/IsolatedFault/ThirtyOrder/FileBackedMessage/Chaos / 无 / FaultInjectionHarnessTest.java、IsolatedFaultWorkerMain.java、ThirtyOrderFixture.java、FileBackedMessageChannel.java
遗留问题 / 下一责任人 / 复核人
无 / 开发（阶段 B）/ 项目负责人
```

### 阶段 B（B01～B05）

**新增配置登记**

| 配置项 | 默认值 | 允许范围 | 切换与回退动作 |
|---|---:|---|---|
| `AI_CAMPAIGN_CONFIRM_PULL_SIZE` | `32` | `1..32` | 环境变量重启生效；可独立调低而不影响表结构 |
| `AI_CAMPAIGN_CONFIRM_MAX_BATCH` | `32` | `1..32` | 支持 H02 分档（32/24/16/8/4/1）；设为 `1` 可立即回退至单条事务路径 |
| `AI_CAMPAIGN_CONFIRM_RETRY_BATCH` | `4` | `1..8` | 重试/补投独立小批上限；设为 `1` 强制重试逐条执行 |
| `AI_CAMPAIGN_CONFIRM_MAX_TX_ATTEMPTS` | `12` | `3..32` | 原始事务组共享尝试上限（含首试、二分、降级、锁重试） |
| `AI_CAMPAIGN_CONFIRM_MAX_SPLIT_DEPTH` | `5` | `0..5` | 失败子批最大二分深度；设为 `0` 关闭二分拆分 |
| `AI_CAMPAIGN_CONFIRM_INVISIBLE_SECONDS` | `15` | `1..60` | 拉取及续期不可见窗口秒数；绝不延长业务 `confirm_by` |
| `ai.campaign.confirm.quarantine-owner` | `campaign-ops-quarantine` | 字符串 | 留空时异常只登记 `OPEN` 不允许按隔离 ACK，保留 Broker 重试/DLQ |

**兼容迁移与回退**：新增 [39-campaign-confirm-quarantine.sql](../sql/ai/39-campaign-confirm-quarantine.sql) 仅创建独立表 `ai_campaign_db.campaign_confirmation_exception`（`CREATE TABLE IF NOT EXISTS`），已在隔离 MySQL 8.0 连续执行两次验证幂等。回退应用版本时保留该表及已有 `consumed_event`、`outbox_event`、`campaign_intent` 事实记录，禁止删表或删去重数据。

```text
任务号 / 问题号 / 负责人 / 状态 / 依赖
B01-B05 / P0-01、P0-02、P0-03、P0-04、P1-03、P1-04、P2-01、P2-02 / 开发 / 通过 / 阶段 A
提交号 / 配置差异 / 迁移与回退步骤
Stage B 提交（按迁移 / 核心实现 / 测试记录三笔提交）/ 见上表新增配置默认值，未修改 JDBC 批量改写开关 / 39-campaign-confirm-quarantine.sql 幂等可重入；可将 AI_CAMPAIGN_CONFIRM_MAX_BATCH=1 切回单条或按提交独立回退代码，回退不删任何业务与去重记录
验证入口 / 输入与预期 / 实际结果 / 跳过项及原因 / 证据位置
独立 Docker MySQL 8.0（含 39 号迁移双跑）+ Redis 7.4.10 运行 LocalEventsBatchClaimTest、OutboxRelayTest、TradeMessagesTest、CampaignConfirmationFaultIsolationTest(F01/F03/F04/F05)、FaultInjectionHarnessTest(F02)、CampaignReservationsTest、PurchaseTimelineObservabilityTest、CampaignQueueTest，及 Replay-Outbox.ps1 语法与 release JAR 审查 / F01(30单第1/17/30过期零回滚、快照/SQL1062二分隔离、32单4坏条预算耗尽与重试隔离)、F02(三点真OS强杀重启)、F03(双实例逆序重叠+不可见窗口续期失败)、F04(断库/死锁/提交丢ACK/语法错不触发拆分风暴)、F05(坏JSON/伪造eventId/重建中混合围栏/未知计数-2/已消费仍排队/隔离→跳过补投→到期优先→在途跳过→人工重放→RESOLVED) 全通过 / LocalEventsBatchClaimTest 3/3、OutboxRelayTest 19/19、TradeMessagesTest 11/11、CampaignConfirmationFaultIsolationTest 11/11、FaultInjectionHarnessTest 4/4、CampaignReservationsTest 19/19、PurchaseTimelineObservabilityTest 1/1、CampaignQueueTest 43/43 全部 0 失败 0 错误；PS 语法 0 错误；release JAR 含 0 注入类 / 仅跳过需 AI_CAMPAIGN_LOAD_TEST=true 的 10k 压测用例（留至 H 阶段）/ LocalEventsBatchClaimTest.java、CampaignConfirmationFaultIsolationTest.java、FaultInjectionHarnessTest.java、39-campaign-confirm-quarantine.sql
遗留问题 / 下一责任人 / 复核人
无（G01 的 F01-F05 统一签收待阶段 G 最终回归）/ 开发（阶段 C）/ 项目负责人
```

### 阶段 C（C01～C03）

**新增观测项登记（无新增配置开关，无表结构变更）**

| 指标名 | 类型与标签 | 用途 |
|---|---|---|
| `ai.campaign.replay.coalesced` | Counter (`phase=verify`) | 统计 `verifyAfterRollback` 并发同键合并次数 |
| `ai.campaign.replay.verifications` | Counter (`trigger`, `outcome`) | 区分 `lua_replay`/`lua_conflict`/`tx_duplicate`/`tx_refusal`/`tx_unknown` 核验结果 |
| `ai.campaign.lookup.requests` | Counter (`source=cache\|primary`) | 将用户主动查单与重放核验、事务冲突分开计数 |
| `ai.campaign.redis.{holds,requests,users,released.mappings,pending}.max` | Gauge（无 `campaignId` 标签） | 在巡检中监控单活动 Redis 占位、请求映射与持久释放保留映射峰值占用 |

**Lua 兼容与回退要求**：`campaign-queue-result.lua`、`campaign-queue-reserve.lua`、`campaign-queue-rebuild.lua` 须同步发布与同步回退，禁止只回退单份 Lua 脚本；新脚本识别旧格式（`persistent == nil`），回退至不识别 `persistent=true` 的旧版本前须先切回兼容脚本或按 V8 规格第 5.3 节安全换代重建。

```text
任务号 / 问题号 / 负责人 / 状态 / 依赖
C01-C03 / P1-01、P1-02、P1-10 / 开发 / 通过 / 阶段 B
提交号 / 配置差异 / 迁移与回退步骤
Stage C 提交（按 C01+C02 后端与 Lua / C03 前端 / 测试与记录三笔提交）/ 无新环境变量、无表结构迁移 / 后端需三份 Lua 同步回退（必要时安全重建）；前端可独立回退；不删除任何持久业务或去重数据
验证入口 / 输入与预期 / 实际结果 / 跳过项及原因 / 证据位置
独立 Docker MySQL 8.0 + Redis 7.4.10 运行 EntryReplayAndRedisRecoveryTest(3/3)、CampaignQueueTest(43/43)、CampaignReservationsTest(19/19)、PurchaseReplayTest(1/1)；lingcanvas-web 运行 npm test (Vitest) 与 npx vue-tsc --noEmit / 验证开放态 REDIS_MQ 全新键 BUSY/SOLD_OUT/queueFull 零新增核验 SQL、verifyAfterRollback 同键合并、未提交临时占位保 503、持久释放留映射且缓存过期售罄后仍可重放/冲突、无主 ABORTED 清映射可同键重申、迟到投影不删新绑定、旧格式兼容、Redis 丢数据暂停→重建仅恢 RESERVED/SOLD→旧代封禁→历史释放可查、以及 CreditsView 丢响应→预查404→售罄/调价保留原键与核对入口并稍后恢复 / 后端 66/66（1 个 10k 压测跳过）全部通过；前端 17/17 文件（118/118 用例）通过且 vue-tsc 0 错 / 仅跳过需 AI_CAMPAIGN_LOAD_TEST=true 的 10k 压测用例（留至 H 阶段）/ EntryReplayAndRedisRecoveryTest.java、uncertainPurchaseRetry.spec.ts、docs/ai-v8-campaign-spec.md
遗留问题 / 下一责任人 / 复核人
无（G01 的 F06、F07 统一签收待阶段 G 最终回归）/ 开发（阶段 D）/ 项目负责人
```

### 阶段 D（D01～D03）

**兼容迁移与部署顺序**
1. 新增幂等迁移 [40-reservation-recovery-kind-index.sql](../sql/ai/40-reservation-recovery-kind-index.sql)（`ai_campaign_db.campaign_reservation` 新增 `VIRTUAL` 生成列 `recovery_kind` 与覆盖索引 `ix_reservation_recovery_kind(status,recovery_kind,next_check_at,reservation_id,campaign_id)`），已在隔离 MySQL 8.0 连续双跑验证幂等；旧版本应用不引用 `recovery_kind`，完全向前兼容。
2. 滚动发布顺序：先应用 40 号迁移并部署 `order-service`（同时保留 `/internal/orders/batch-lookup` 与 `OrderView`），再部署 `campaign-service`（切换到 `/internal/orders/batch-lookup-v2`；若遇未升级的旧 `order-service` 返回 404/405/501，自动按 `reservationLookups` 8 线程有界回退到按用户过滤单查，绝不将不支持或超时误判为 `NOT_FOUND`）。

**新增观测项登记（零业务 ID 标签）**

| 指标名 | 类型与标签 | 用途 |
|---|---|---|
| `lingcanvas.campaign.recovery.stock.by_kind` | Gauge (`kind=terminal_hint\|unbound\|bound`) | 三类 `RESERVED` 总存量 |
| `lingcanvas.campaign.recovery.overdue.seconds.by_kind` | Gauge (`kind=terminal_hint\|unbound\|bound`) | 三类相对 `next_check_at` 的最老逾期秒数 |
| `lingcanvas.campaign.recovery.waves` | Counter | 每轮扫描执行波次数 |
| `lingcanvas.campaign.recovery.claim.{candidates,acquired,skipped}` | Counter | 多实例认领候选数、实际领取数与 `SKIP LOCKED` 跳过数（用于算重叠率） |
| `lingcanvas.campaign.recovery.lease.expired` | Counter | 认领租约在核查落库前已过期的次数 |
| `lingcanvas.campaign.recovery.null_check.repaired` | Counter | 异常 `RESERVED` 行 `next_check_at IS NULL` 自动修复计数 |
| `lingcanvas.campaign.recovery.overdue.warn` | Counter (`status=PENDING_PAYMENT\|CLOSING`) | 已绑单超复查期限后触发限频告警计数 |
| `lingcanvas.campaign.recovery.retries` | Counter (`reason=deferred\|create_replay\|terminate`) | 各类重试动作分项计数 |
| `lingcanvas.campaign.recovery.rpc` | Counter (`path=batch_v2\|single`, `outcome=ok\|error\|unsupported`) | 批查 v2、不支持回退及单查 RPC 结果分布 |
| `ai.order.stage` | Timer (`stage=batch_lookup_v2`, `outcome=ok\|error`) | Order 内部批查 v2 阶段耗时 |

```text
任务号 / 问题号 / 负责人 / 状态 / 依赖
D01-D03 / P1-05、P1-06、P2-01 / 开发 / 通过 / 阶段 C
提交号 / 配置差异 / 迁移与回退步骤
Stage D 提交（按 40 号索引迁移 / D01 协议与客户端 / D02-D03 分类恢复与调度 / 测试与容量表四笔独立提交）/ 无新增环境变量，复用既有 64 批与 8 线程查询池；先升 Order 再升 Campaign / 40 号迁移幂等可重入，回退应用版本时保留虚拟列与索引不删任何业务表数据；保留旧 /internal/orders/batch-lookup 与 OrderView
验证入口 / 输入与预期 / 实际结果 / 跳过项及原因 / 证据位置
独立 Docker MySQL 8.0（含 40 号迁移连续双跑）运行 TradeMessagesTest(11/11)、OrderBatchLookupV2Test(2/2)、OrderExpiryTest(14/14)、PaymentLookupTest(3/3)、CampaignOrdersBatchV2ProtocolTest(3/3)、CampaignReservationsTest(19/19，1 个 10k 压测跳过)、ReservationRecoveryStageDTest(5/5) / 验证 batch-lookup-v2 显式 FOUND(含 userId)+NOT_FOUND、旧 v1 接口兼容、缺项/重复/非法状态/超时绝不误判 NOT_FOUND、404/405/501 受限单查回退、ORDER_OWNER_MISMATCH 与单批 QUOTA_MISMATCH 裁决一致、25%/50%/25% 配额及三向借用、EXPLAIN 确认三类均走 ix_reservation_recovery_kind 覆盖索引且无 filesort、多实例 SKIP LOCKED 跳过整页 64 行与部分 20 行继续推进（并修正 bindBatch IN 锁放大：FORCE INDEX PRIMARY + FOR UPDATE OF r）、事件先到/绑定先到/终态先落库竞态、零/未知更新计数(0/-2/-3)复核、NULL next_check_at 修复告警、以及可控时钟下 PENDING_PAYMENT/CLOSING/逾期有界退避与 F08 漏 PAID/CLOSED 兜底恢复 / 全部 56 条执行用例 0 失败 0 错误 / 仅跳过需 AI_CAMPAIGN_LOAD_TEST=true 的 10k 压测用例（留至 H 阶段）/ OrderBatchLookupV2Test.java、CampaignOrdersBatchV2ProtocolTest.java、ReservationRecoveryStageDTest.java、40-reservation-recovery-kind-index.sql、docs-2/v92-d03-recovery-capacity.md
遗留问题 / 下一责任人 / 复核人
无（G01 的 F08 统一签收待阶段 G 最终回归；H 阶段补填容量表实测数据）/ 开发（阶段 E）/ 项目负责人
```

### 阶段 E（E01～E03）

**配置变更与隔离修复登记（零库表结构变更，未预改发送器/桶数/JDBC 批量开关）**
- `AI_MQ_THREADS_CAMPAIGN_CONFIRM`：由 `RocketTransport.configuredConsumerThreads("campaign-confirm")` 接入 `CampaignConfirmation.resolveWorkerCount`，实际控制 `SimpleConsumer` 工作线程数（校验 `1..16`，为 `0` 回退 `max(2, perActivity)`）；启动日志打印实际生效线程数。
- `AI_MQ_THREADS_ORDER_CREATE=0`：保留原语义（RocketMQ PushConsumer SDK 默认 20 线程），在启动日志显式标注 `20 (sdk-default)` 并在 `production.env.example` 补充说明。
- `compose.production.yaml`：补齐 `campaign-redis-data` 卷名 `${LC_RELEASE_VOLUME_PREFIX}_campaign-redis-data`，消除生产/压测合并配置落回 `lingcanvas-ai-v0_campaign-redis-data` 的卷隔离缺陷。
- `compose.yaml` 与 `production.env.example`：透传 B 阶段微批确认环境变量（`PULL_SIZE=32 / MAX_BATCH=32 / RETRY_BATCH=4 / MAX_TX_ATTEMPTS=12 / MAX_SPLIT_DEPTH=5 / INVISIBLE_SECONDS=15`）并显式写出 `AI_ORDER_DB_POOL_SIZE=16`；`AI_RECONCILIATION_ENABLED` 保持默认 `false`。

```text
任务号 / 问题号 / 负责人 / 状态 / 依赖
E01-E03 / P1-03、P1-07、P1-08、P1-09、P1-12 / 开发 / 通过 / 阶段 D
提交号 / 配置差异 / 迁移与回退步骤
Stage E 提交（按 E01 只读对账与迟到款证据 / E02 Outbox 指标与锁采样脚本 / E03 线程参数与卷隔离修复 / 测试与审计文档四笔独立提交）/ 见上文配置变更及 docs-2/v92-e03-config-audit.md 两份脱敏生效配置；未改变既有业务默认值（池 24/5、批量 32/8、对账默认关闭、模拟支付保持开启）/ 无库表迁移，四笔提交均可按功能独立回退，不删任何异常台账与对账记录
验证入口 / 输入与预期 / 实际结果 / 跳过项及原因 / 证据位置
独立 Docker MySQL 8.0 + Redis 7.4.10 运行 OutboxRelayTest(19/19)、LocalEventsBatchClaimTest(3/3)、OutboxMetricsStageETest(1/1)、TradeMessagesTest(11/11)、PurchaseTimelineObservabilityTest(1/1)、StageEConfigAndF10InterleavingTest(2/2)、OrderBatchLookupV2Test(2/2)、OrderExpiryTest(14/14)、PaymentAndCloseF09Test(2/2)、PaymentLookupTest(3/3)、PaymentConcurrencyTest(6/6)、ReconciliationTest(5/5)、ReconciliationStageETest(1/1)；实测 Sample-DbLocksAndOutbox.py（MySQL 8.0 五表并发锁等待 + 未来定时 Outbox）与 docker compose config 双环境渲染 / 验证 F09（重复支付/发放幂等、取消与支付竞争、关单后迟到款不重开不误发并形成含渠道交易号/金额/处置状态的 order_exception 与 MANUAL 对账单）、默认关闭只读四库对账区分 5m 传播中与超时差异、E02 按 service/topic 排除未来定时积压及捕获 queue_bucket/stock/quota/intent/outbox 五类锁等待与索引、E03 线程参数接入与卷前缀隔离、以及 F10 两场活动叠加普通业务交错零串单 / 70/70 自动化用例全部通过（0 失败 0 错误 0 跳过）；E02 实测采样命中全部 5 类锁等待且未来定时不计积压；docker compose config 核实本地/发布双栈卷名完全隔离 / 无跳过项；未执行任何带压实验（留至 H 阶段）/ PaymentAndCloseF09Test.java、ReconciliationStageETest.java、OutboxMetricsStageETest.java、StageEConfigAndF10InterleavingTest.java、scripts/ai/Sample-DbLocksAndOutbox.py、docs-2/v92-e03-config-audit.md
遗留问题 / 下一责任人 / 复核人
无（G01 的 F09、F10 统一签收待阶段 G 最终回归；Order 发送隔离与热点锁优化待 H 阶段实测数据决定）/ 开发（阶段 F）/ 项目负责人
```

### F 阶段前评审修补（9 项 P0/P1/P2 修补）

**保持不变的边界（未做架构级改造）**：正常事务批上限 `32`、重投事务批上限 `4`、批量绑单上限 `64`、`16` 排队计数桶、Redis Lua 快速准入、Redis Pipeline 批量投影、严格落盘配置、`30s` 确认截止时间（`confirm_by`）、以及现有支付/库存事务边界均原样保留。

**新增幂等迁移与配置项**
- 新增 [41-campaign-confirm-replay-lifecycle.sql](../sql/ai/41-campaign-confirm-replay-lifecycle.sql)（为 `campaign_confirmation_exception` 幂等补齐 `replay_attempts`、`replay_temp_failures`、`last_replay_error`、`last_operator`、`last_operated_at`、`disposition` 并扩展状态约束允许 `EXPIRED`，已在隔离 MySQL 8.0 连续双跑通过）。
- 新增独立调度周期参数（均为可调初始默认值）：`ai.campaign.queue.metrics-ms=5000`（Redis 监控采样）、`ai.campaign.recovery.overdue-ms=2000`（最老逾期 `LIMIT 1` 查询）、`ai.campaign.recovery.stock-ms=20000`（分类存量聚合）、`ai.campaign.recovery.null-repair-ms=10000`（异常空 `next_check_at` 修复）。

```text
任务号 / 问题号 / 负责人 / 状态 / 依赖
Pre-F 1-9 / 评审修补 P0(#1-#4)、P1(#5-#8)、P2(#9) / 开发 / 通过 / 阶段 B-E
提交号 / 配置差异 / 迁移与回退步骤
按 P0 容错与对账(#1-#4) / P1 窗口续期、重放闭环、恢复统计与合并查询(#5-#8) / P2 回滚指标拆分(#9) 及文档测试分段提交 / 见上文 4 个独立采样/维护周期初始值，未改任何核心批量/桶数/事务边界 / 41 号迁移幂等可重入，回退应用时保留新增列与异常处置记录，不删任何业务与去重事实
验证入口 / 输入与预期 / 实际结果 / 跳过项及原因 / 证据位置
独立 Docker MySQL 8.0（含 41 号迁移连续双跑）+ Redis 7.4.10 运行 TradeMessagesTest(11/11)、CampaignConfirmationFaultIsolationTest(17/17)、CampaignQueueTest(44/44)、CampaignReservationsTest(19/19，跳过 1 个 10k 压测)、ReservationRecoveryStageDTest(6/6)、ReconciliationStageETest(3/3)、ReconciliationTest(5/5)，及 mvn package 释放包检查 / 1) 30 单第 1/17/30 条真实 SQL 1062 二分隔离均 <=12 次尝试提交 29 单隔离 1 单，真共享故障 3 个互不重叠子批在 5 次尝试停拆零误隔离；2) Redis 监控 Pipeline 采样独立 5s 调度，采样异常不暂停活动、保留上次指标与时间戳并记录 error；3) 对账显式判空消除 PENDING_PAYMENT/CLOSED 自动拆箱 NPE，单行异常登记 MANUAL 后继续推进游标；4) 批量内存核对 purchaseNo/reservationId/orderNo/userId/amountFen/credits/库存流水，捕获 A↔B 互换错绑且不增逐笔 RPC；5) DeliveryHandle 独立续期截止时间，左半续期不误标右半；6) REPLAY_PENDING 完整流转 RESOLVED / ISOLATED(确定性失败与有界 3 次临时失败) / EXPIRED(维护与消费内联到期)；7) 恢复 1s 扫描零全表聚合，最老逾期 LIMIT 1 经 EXPLAIN 确认走 ix_reservation_recovery_kind 无 filesort，DB 预算繁忙立即跳过；8) 异常表查询移入 CONFIRM 并发预算并与 consumed_event 合并为单条 UNION ALL（EXPLAIN 确认 PRIMARY + uk_confirm_exc_identity）；9) 拆分 tx.rollback / tx.outcome.unknown / tx.admission.rejected / rollback.first.impact(29) / rollback.total.impact / quarantine.success / 执行 104 条用例全部通过（0 失败 0 错误）；release JAR 零注入类 / 仅跳过需 AI_CAMPAIGN_LOAD_TEST=true 的 10k 压测用例（留至 H 阶段）/ CampaignConfirmationFaultIsolationTest.java、CampaignQueueTest.java、ReservationRecoveryStageDTest.java、ReconciliationStageETest.java、41-campaign-confirm-replay-lifecycle.sql
遗留问题 / 下一责任人 / 复核人
无（待进入阶段 F 完善压测与统计脚本）/ 开发（阶段 F）/ 项目负责人
```

### 阶段 F（F11～F13）

```text
任务号 / 问题号 / 负责人 / 状态 / 依赖
F11-F13 / P1-04、P1-06、P1-11、P1-12 / 开发 / 通过 / 阶段 E 与 9 项评审修补
提交号 / 配置差异 / 迁移与回退步骤
Stage F 提交（F11 压测引擎与 CLI 扩展 / F12 复位防污染与配对统计 / F13 构建切换手册与离线单测，阶段完成后统一推送一次）/ 无生产配置变更，保留 Test-CampaignLoad.py 原有全部参数与默认小规模口径，新增 --segmented 与独立调度/预算/统计工具 / 无库表迁移，纯脚本与文档可随时独立回退
验证入口 / 输入与预期 / 实际结果 / 跳过项及原因 / 证据位置
python -B -m py_compile 与 python -B -m unittest discover -s scripts/ai/tests -v（13/13），另实测 Summarize-LoadPairs.py --historical docs/ai-v91-loadtest-raw.json 与 Prepare-LoadTestStack.py budget / reset --dry-run / 验证 F11 时间分段无重漏(27万请求30窗与非整除窗)、模拟时钟计划数=实发+未发、流式 JSONL、独立 200 QPS 查单与客户端可支付耗时、60/20/20 可复现支付取消自然到期比例且自然到期零调支付取消、分段核账与自然到期独立断言、容量保护守卫；验证 F12 卷/端口/双 Redis 隔离与 7 类第 3.1 节残留污染全部退出码 2 拒绝、超 10,000 占位与重建双倍内存报错、历史 100/150/200 QPS 口径精准还原、线性插值四分位(n-1)*p、缺值不计零、空样本不报 P99、A/A Q3 与 AB/BA 全部判定分支；验证 F13 四版本/6 档位/双配置与观测开销对照协议 / 13/13 离线单测与全部 CLI 实测均通过（0 失败 0 错误）/ 未执行任何实压（按规范留至 H 阶段）/ scripts/ai/campaign_load_engine.py、scripts/ai/Test-CampaignLoad.py、scripts/ai/Prepare-LoadTestStack.py、scripts/ai/Summarize-LoadPairs.py、scripts/ai/tests/test_stage_f_tools.py、docs-2/v92-f13-build-and-switch-playbook.md
遗留问题 / 下一责任人 / 复核人
无（待进入阶段 G 执行 G01-G03 全量功能回归与交接冻结）/ 开发（阶段 G）/ 项目负责人
```

### 阶段 G（G01～G03）

```text
任务号 / 问题号 / 负责人 / 状态 / 依赖
G01-G03 / 全量功能回归、F01-F10 开发侧验收、发布包审查与外测冻结交接 / 开发（用户授权阶段末统一推送） / 通过（开发交付段完成；G03 接收回执待独立测试人员签回） / 阶段 A-F 与 9 项评审修补
提交号 / 配置差异 / 迁移与回退步骤
代码基线 839f082（对齐 EntryReplayAndRedisRecoveryTest 解耦监控采样调用与 CampaignReservationsTest 跨容器时钟余量）+ 本阶段 G 交付冻结文档提交（origin/main 最新 HEAD）；无新增生产配置与库表变更；全部迁移 01..41 已验证双跑幂等，安全回退步骤与双套配置差异详见 docs-2/v92-g02-qa-handoff.md
验证入口 / 输入与预期 / 实际结果 / 跳过项及原因 / 证据位置
独立临时 Docker MySQL 8.0（01..41 双跑）+ Redis 7.4.10 运行全部 7 个后端模块测试、CatalogRedisTest(AI_CATALOG_REDIS_TEST=true)、GrantConcurrencyTest(AI_V0_TEST=true)、7 项 Test-Schema.ps1 SQL 约束、Test-CampaignAdmission.ps1 Lua 准入校验、lingcanvas-web Vitest+vue-tsc、Stage F Python 离线单测，以及 mvn -q package -DskipTests -pl lingcanvas-ai -am 与 7 个 JAR 零故障注入审查 / F01-F10 与全量功能用例全绿、发布 JAR 含 0 故障注入类、无未跟踪交付物 / 后端 361 条已执行用例全部通过（0 失败 0 错误：outbox 23、trade 35 含 CatalogRedisTest 8、campaign 102、order 21、pay 6、creation 174 含 GrantConcurrencyTest 1）；前端 17/17 文件（118/118）且 vue-tsc 0 错；Python 工具 13/13 通过；Schema 7/7 与 Lua 准入通过；7 个发布 JAR 零故障注入类并登记 SHA-256 / 显式跳过 5 条：CampaignReservationsTest#tenThousandUsersCompeteForOneThousandUnits(1 条，属 H 阶段压测) 与 InfrastructureTest(4 条，需完整 RocketMQ 5.2.0 18081 代理栈)；另 PowerShell 7.2 端到端脚本 Test-Trade/Test-DeadLetter/Test-OutboxFailure 转交 G03 QA 冒烟 / docs-2/v92-g02-qa-handoff.md
遗留问题 / 下一责任人 / 复核人
状态为“待外测”，收到 H 阶段完整报告前不宣告整改完成或性能提升 / 独立测试人员（执行 G03 接收冒烟与 H01-H06 集中压测） / 项目负责人
```

### 阶段 G 外测前修补（Pre-H，响应独立审查报告 [v92-preload-review.md](v92-preload-review.md)）

```text
任务号 / 问题号 / 负责人 / 状态 / 依赖
Pre-H 1-6 / 独立审查 4 项严重问题 + 3 版本 SQL 对齐 + 冒烟脚本参数化 / 开发 / 工具与制品整改通过（真实 RocketMQ 冒烟待 G03 在 Docker Linux + PS 7.2 环境补跑） / 阶段 G (5668240)
提交号 / 配置差异 / 迁移与回退步骤
Pre-H 提交组（1: Verify-ReleaseArtifacts 构建与 10 制品核验 / 2: compose.isolated.yaml + compose.isolated-prod.yaml + isolated.env.example + Prepare-LoadTestStack 先检后删与三版本对齐 + 7 份冒烟/采样脚本参数化 / 3: campaign_load_engine 即刻查单回调与三类核账反例修复 + Test-CampaignLoad 末窗排空与同单支付分位数 + Summarize-LoadPairs 防误判 + 17 项工具单测 / 4: 更新 F13/G02-G03 文档并归档独立审查报告，阶段末一次性推送）/ 无业务 Java 代码与数据库表结构改动（业务源码仍锚定 839f082）；纯构建、隔离部署覆盖与压测核验脚本改动均可独立回退
验证入口 / 输入与预期 / 实际结果 / 跳过项及原因 / 证据位置
1) Verify-ReleaseArtifacts.py 先在原工作区检出旧 Order/Pay 含 19/17/1 个陈旧内嵌类及缺失特征，再用显式 7 服务模块命令从零重打包 10 个 JAR 并验证 0 故障类与内嵌库 0 差异；2) 空目录解出 git archive HEAD 离线重打包并与工作区逐模块比对 classes_sha256；3) git archive ea16206 / fdd42f7 / HEAD 核验三版本 SQL 清单；4) docker compose config 离线实测 Profile L 与 Profile P 渲染及错误卷/端口/SQL 版本在 down -v 前拦截；5) python -B -m unittest discover -s scripts/ai/tests -v（17/17，含 60 秒虚拟时钟即时查单与全部 4 组审查反例）+ 6 份 PS 冒烟脚本语法检查 / 10/10 制品构建核验通过且干净归档与工作区 classes_sha256 10/10 零差异；三版本 SQL 清单 0 违规；Profile L/P 渲染通过、违规配置退出码 2 拦截；17/17 离线工具单测与 6 份 PS 语法全通过 / 本机 Docker Desktop Linux 引擎当前未启动且未安装 PowerShell 7.2，因此真实 RocketMQ 完整栈冒烟（Test-Trade / Test-OutboxFailure / Test-DeadLetter / InfrastructureTest[AI_V0_TEST+AI_DLQ_TEST]）透明留作 G03 隔离环境首关验证，未声称已执行 / scripts/ai/Verify-ReleaseArtifacts.py、deploy/ai/compose.isolated.yaml、deploy/ai/compose.isolated-prod.yaml、deploy/ai/isolated.env.example、scripts/ai/Prepare-LoadTestStack.py、scripts/ai/campaign_load_engine.py、scripts/ai/Test-CampaignLoad.py、scripts/ai/Summarize-LoadPairs.py、scripts/ai/tests/test_stage_f_tools.py、docs-2/v92-g02-qa-handoff.md
遗留问题 / 下一责任人 / 复核人
状态仍为“待外测”；须在具备 Docker Linux 与 PowerShell 7.2 的独立测试机上先通过 G03 完整冒烟（含真实 RocketMQ 与 DLQ），再进入 H01-H06 / 独立测试人员（执行 G03 接收冒烟与 H01-H06 集中压测） / 项目负责人
```

**最终签收记录**　基准版本 ____　最终版本 ____　配置 ____　外测报告 ____　修补及复测记录 ____　遗留风险 ____　签收人及日期 ____　结论 ____。
