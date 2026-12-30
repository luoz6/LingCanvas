# V9.2 阶段 G（G01～G03）全量功能回归报告与独立压测交接包

> **执行入口已更新**。请从 [压测交接2](压测交接2.md) 开始。本文保留冻结版本、制品摘要和历史验收记录。第 5 节旧命令已由新流程替代，尤其是 G03、H01、H05 和 H06。

> **当前交付状态**：**待外测（已完成 Pre-H 外测前审查修补）**。阶段 A～G 全部开发、9 项评审修补、本地功能回归，以及针对独立审查报告 [v92-preload-review.md](v92-preload-review.md) 的全部外测前修补（10 制品全模块重打包与字节码/内嵌库校验、先渲染后删卷隔离保护、三版本 SQL 对齐、即时实时查单与末窗排空、核账与 A/B 统计反例守卫、冒烟脚本参数化）已完成并冻结推送。  
> **红线声明**：A～G 及 Pre-H 阶段**未执行任何带目标 QPS 的压测、试压或长稳实验**；收到独立测试人员完成 G03 真实 RocketMQ 冒烟与 H01～H06 完整报告并进入 I 阶段签收前，**不宣告整改完成或性能提升**。

---

## 1. 远端版本清单与制品审查（G03 冻结基线）

所有对照版本均可直接从远端 `origin/main` 历史提交通过 `git worktree` 干净检出，禁止使用开发机本地私有目录。

| 版本代号 | 定位与用途 | 远端 Git 提交 | 数据库迁移范围 | 构建产物属性 |
|---|---|---|---|---|
| **Benchmark A（基准 A）** | V9.1 重建基线（H01 A/A 与 AB/BA 对照基准，见 [v92-a01-baseline.md](v92-a01-baseline.md)） | `ea16206` | `01..38` + `local-offers.sql` | 普通 release JAR（零 V9.2 改动） |
| **Control B-only（仅 B 阶段对照）** | H02 快筛对照：仅含 B01～B05 微批确认隔离 | `fdd42f7`\* | `01..39` + `local-offers.sql` | 普通 release JAR（零故障注入类） |
| **Candidate B（正式候选版）** | H01/H02/H03/H05/H06 正式候选（含阶段 A～F、9 项评审修补、阶段 G 回归及 Pre-H 交付工具/制品修正） | 业务源码基线 `839f082`（`src/main` 同 `d42265c`，业务代码零漂移）+ 本次 Pre-H 交付/工具冻结提交（对应 `origin/main` 最新 `HEAD`） | `01..41` + `local-offers.sql` | 普通 release JAR（全部 10 个制品，零故障注入类，内嵌框架库零陈旧） |
| **压测与核验工具集** | F11 分段发压与即刻查单、F12 先检后删复位与严格成对统计、制品字节码核验、E02 锁采样、A03 时间线排查 | 本次 Pre-H 冻结提交（`origin/main` 最新 `HEAD`） | — | Python 3.10+ 纯标准库 + 参数化 PS 7.2 冒烟脚本 |
| **Fault-Test Build（专用故障测试）** | 仅用于 H04 / F02 真实 OS 强杀重启演练，**禁止用于性能对照** | 同业务源码基线 `839f082`（仅存在于 `src/test/java`） | `01..41` + `local-offers.sql` | 仅限 `mvn test` 测试类路径，**永不打入发布 JAR** |

> \* 关于 `fdd42f7` 的透明说明见 [v92-f13-build-and-switch-playbook.md](v92-f13-build-and-switch-playbook.md#L17)：Pre-F 评审修补（`d42265c`）修正了单条 SQL 1062 第 1 位父子批重叠误停拆、单句柄 MQ 续期与合并异常查询，H02 报告须注明 B-only 对照是否叠加该修补。

### 1.1 普通发布构建零故障注入审查、内嵌依赖一致性与 10 制品摘要（Pre-H 修正版）

> **历史记录保留与更正说明**：提交 `5668240` 初版交接表曾误用聚合命令 `mvn -pl lingcanvas-ai -am package -DskipTests`（在干净目录产出 0 JAR，在旧工作区残留了旧版 Order/Pay JAR 与陈旧内嵌 `trade/outbox/rocketmq` 依赖，已由 [v92-preload-review.md](v92-preload-review.md) 检出）。以下为使用显式 7 服务模块构建命令并通过 [Verify-ReleaseArtifacts.py](../scripts/ai/Verify-ReleaseArtifacts.py) 在工作区与空目录 `git archive HEAD` 双重干净重建核验后的 **全部 10 个制品清单**（全部 10 个 JAR 的业务类/Lua 确定性内容摘要 `classes_sha256` 跨目录 **10/10 逐字节零差异**，`fault_leaks=0`，四个 AI 服务内嵌的 `trade/outbox/rocketmq` 框架类 **0 差异**）：

```powershell
# 唯一受支持的完整发布构建与自动审计命令（首次联网构建去掉 --offline）
python -B scripts/ai/Verify-ReleaseArtifacts.py --worktree <WORKTREE_DIR> --variant candidate-b --build --clean --threads 3 --out candidate-b-artifacts.json
```

| 模块 | 发布制品路径 | 业务类/Lua 数 | 故障类 / 内嵌库差异 | 确定性业务类摘要 `classes_sha256`（跨机可复核） | 本机本次干净重建整包 `SHA-256` |
|---|---|---:|---:|---|---|
| `campaign` | `lingcanvas-ai/lingcanvas-ai-campaign-service/target/lingcanvas-ai-campaign-service-0.0.1-SNAPSHOT.jar` | 165 | 0 / 0 | `9AB1232BB915FF29388562A32B2A02FC8514A89504B10D2FDD4C62124F7E163D` | `F322D0932F9D77F3DE32D93B933A70B539CAE3A9C69820F10D884345C3181474` |
| `order` | `lingcanvas-ai/lingcanvas-ai-order-service/target/lingcanvas-ai-order-service-0.0.1-SNAPSHOT.jar` | 20 | 0 / 0 | `66B21487595CC0073AD791425A75BBBC476F79A5A9C63A7BA38F41EBFB95DEF1` | `C1A590F9EFAB10306FAE2EA4EA71B60D2E0D3B2762CF44629A57BF0C7254FA70` |
| `pay` | `lingcanvas-ai/lingcanvas-ai-pay-service/target/lingcanvas-ai-pay-service-0.0.1-SNAPSHOT.jar` | 15 | 0 / 0 | `27FF4B4916D6D1B512E25C4E0FBBC5145CCDFB227846AFD2835E6E98693F3EB2` | `C918D1205E2B71C604825B0529666872D00AA1F588B0FF66173BF469EEB0767E` |
| `creation` | `lingcanvas-ai/lingcanvas-ai-creation-service/target/lingcanvas-ai-creation-service-0.0.1-SNAPSHOT.jar` | 286 | 0 / 0 | `F670CD9FCC6DAF1347527A221643085BA1D8501DF684422496B690774D02CFC3` | `B9231C7F3D6DE6D53D6B6D7377E3AE001ECE9549A08B041ACBB4D5685A67014A` |
| `trade` | `lingcanvas-ai/lingcanvas-ai-trade/target/lingcanvas-ai-trade-0.0.1-SNAPSHOT.jar` | 43 | 0 / — | `DB72C03561F68D024EC468A795E8F700464537619A31D0964E20EDAC164B60DF` | `29360759719A9A767DC8BF0317196CDD4DB266FB9CD426DFF6E05C5541E5F912` |
| `outbox` | `lingcanvas-ai/lingcanvas-outbox-framework/target/lingcanvas-outbox-framework-0.0.1-SNAPSHOT.jar` | 20 | 0 / — | `7E2CA7182A500AE9E006A9D77F8DCA69EE89334F1EC5669414994335133F0972` | `1C4A7F93B1EC9BB7585A51996D98B31773A7CCDFAE089B484E380079A575FCCC` |
| `rocketmq` | `lingcanvas-ai/lingcanvas-rocketmq-framework/target/lingcanvas-rocketmq-framework-0.0.1-SNAPSHOT.jar` | 1 | 0 / — | `88B02A589575D0CCD28B4B349423472380DB19C53124657398A7827682C99435` | `9B0F24AF6EEB7B6B59C12FC028C010E4FCD37409AA9660D3D78C835F0F701EC4` |
| `gateway` | `lingcanvas-server/lingcanvas-gateway-service/target/lingcanvas-gateway-service-0.0.1-SNAPSHOT.jar` | 33 | 0 / — | `277F4218BB19B2F1C4A2EBC9C8AFE37B94772067A7B8616B8EE426FB611C5B53` | `FAE4CB39F53B75A819DB1A8D7001B90CAE2134B677AA2DF9D4295BE9D2516B15` |
| `base-data` | `lingcanvas-server/lingcanvas-base-data-service/target/lingcanvas-base-data-service-0.0.1-SNAPSHOT.jar` | 13 | 0 / — | `B28F955F8CDC69E81EDB145F1A5AD04BC12B14311BFAE7B9CAEF96814456050E` | `207A6C1955DFF464A065A68A953134B78422DCA724DF53D865A97668131CB7A2` |
| `user` | `lingcanvas-server/lingcanvas-user-service/target/lingcanvas-user-service-0.0.1-SNAPSHOT.jar` | 29 | 0 / — | `3817E347B277C205AF1DBFD94260BB170321F0839686091554A0AD51D2CCE235` | `8ECA7EFF0F8187F496EE330A2170DC7723119D7BF20EBC39D1C3BD9B01CA42F1` |

> 说明：Spring Boot 打包时间戳会随构建时刻变化导致整包 `SHA-256` 不同，跨构建机一致性请优先核对 `classes_sha256`（已实测与空目录 `git archive HEAD` 构建 **10/10 完全一致**）并登记本机实际部署批次的整包 `SHA-256`。

### 1.2 三版本 SQL 种子清单与 LF 规范化摘要

| 版本 (`--variant`) | 必须包含的 SQL 文件 | 禁止出现的高版本 SQL | LF 规范化 `seed_manifest_sha256` |
|---|---|---|---|
| `benchmark-a` (`ea16206`) | `01..38` + `local-offers.sql` | `39`, `40`, `41` | `331672b3ca92b89d3b315ac47591a014b4292582a4c3f74cb5f77f6e9345c52c` |
| `control-b-only` (`fdd42f7`) | `01..39` + `local-offers.sql` | `40`, `41` | `58753d1d39359bccea95d1e734dcd5152b387c0b1861a8c5dbf196dc027aa6e2` |
| `candidate-b` (`HEAD`) | `01..41` + `local-offers.sql` | 无 | `43c82fb97918c79bbb4903f56509afd91e226306b82923a0ad82d74693d26519` |

### 1.3 未跟踪文件清查（G02 / Pre-H）

冻结前已执行 `git status -s` 核验：所有代码、隔离 Compose 覆盖文件、迁移 SQL（`39`、`40`、`41`）、压测/核验/冒烟脚本、独立审查报告 [v92-preload-review.md](v92-preload-review.md) 与交付文档均已纳入 Git 版本控制并推送远端。开发机本地仅存在 7 个不纳入版本库的个人环境辅助文件（`.local-data/`、`deploy/ai/compose.local-infra.yaml`、`deploy/ai/gateway-local-routes.yml`、`scripts/ai/Start-LocalEnv.ps1`、`Stop-LocalEnv.ps1`、`start-local.cmd`、`stop-local.cmd`），远端干净克隆完全不依赖它们。

---

## 2. G01 开发侧故障场景验收证据表（F01～F10）

下表对应执行计划 G01 左列（固定样本、真实 MySQL 8.0 + Redis 7.4.10 及独立 OS 子进程验证，全部通过）；右列带压指标留给独立测试人员在 H04 及对应场景补验。

| 场景 | 自动化验证入口 | 固定输入与注入点 | 实测结果、逐笔账本与恢复核验 |
|---|---|---|---|
| **F01** | `CampaignConfirmationFaultIsolationTest` (17/17) | 30 单中第 1/17/30 位分别注入已过期、快照坏数据、真实 MySQL `1062` 唯一约束冲突；另测 32 单含 4 条坏数据压低尝试预算强退 | 过期单零回滚直接裁决；第 1/17/30 位真实 SQL 1062 在互不重叠共享故障判定与 BFS 二分下均在 `<= 12` 次尝试内隔离 1 条并提交其余 29 条（`rollback.first.impact=29`，`quarantine.success=1`）；4 坏条预算耗尽有序退出，已提交子批零重复扣库，未确认清单留在重试批（上限 4）收敛 |
| **F02** | `FaultInjectionHarnessTest` (4/4) | 30 单 `REDIS_MQ` 固定夹具，在独立 OS 子 JVM 中于 `BEFORE_COMMIT`、`AFTER_COMMIT_BEFORE_ACK`、`AFTER_PARTIAL_ACK`（10 ACK / 20 未 ACK）调用 `Process.destroyForcibly()` 强杀并重启 | `BEFORE_COMMIT` 全量回滚 30 条后重投成功；`AFTER_COMMIT_BEFORE_ACK` 与 `AFTER_PARTIAL_ACK` 重启重投由 `consumed_event` 幂等去重，最终库存/预占/配额/流水/Outbox 逐笔守恒，注入点与投递日志 JSON 完整可查 |
| **F03** | `CampaignConfirmationFaultIsolationTest` + `LocalEventsBatchClaimTest` (3/3) | 双实例逆序重叠投递同一批事件；模拟 `DeliveryHandle` 独立不可见窗口即将到期、左半续期成功/右半未续期以及续期失败 | `LocalEvents.claimBatch` 按事件号精确维护结果映射无重复业务效果；子批前按最早未完成句柄定向续期，左半续期绝不误标右半，续期失败立刻停止高成本重试且不延展业务 `confirm_by` 30 秒截止线 |
| **F04** | `CampaignConfirmationFaultIsolationTest` | 注入连接中断、死锁（最多 3 次释放许可+退避重试）、提交响应丢失（`tx.outcome.unknown`）、公共语法/模式错误及跨 3 个互不重叠子批的共享故障 | 数据库断连/提交结果未知/公共 SQL 错立停零拆分风暴；真共享故障 5 次尝试即停且零误隔离；精确拆分 `tx.rollback`、`tx.outcome.unknown`、`tx.admission.rejected` 计数，错误时不误 ACK |
| **F05** | `CampaignConfirmationFaultIsolationTest` + `CampaignQueueTest` (44/44) | 坏 JSON、伪造/未校验 `eventId`、重建期混合旧代终态与跨代排队项、重复用户、`consumed_event` 未知更新计数 `-2`、已消费却仍排队项、以及 `OPEN → ISOLATED → REPLAY_PENDING → RESOLVED / ISOLATED(确定性失败与3次临时失败上限) / EXPIRED` 全状态机 | 未验证事件号记入 `message:*` 摘要键不误封正常事件；受围栏保护的排队项不误记已消费；仅可靠落库 `ISOLATED` 后才按异常 ACK 并停自动补投；人工重放记录次数/错误/操作人/时间并可完整退出 `REPLAY_PENDING`，到期裁决不受阻 |
| **F06** | `EntryReplayAndRedisRecoveryTest` (3/3) + `CampaignQueueTest` + `PurchaseReplayTest` (1/1) + `uncertainPurchaseRetry.spec.ts` (3/3) | Lua 后 T1 前宕机、提交后丢响应、`verifyAfterRollback` 并发同键合并、无主 `ABORTED` 占位与持久释放（`persistent=true`）、缓存过期后售罄原键重放与异参冲突、前端丢响应遇售罄/调价 | 开放态全新键 `BUSY`/`SOLD_OUT`/`queueFull` 零新增主库核验 SQL；未提交临时占位保 503；持久释放留映射支持原键查回与冲突检测；无主 `ABORTED` 清映射允许同键重申；迟到投影不删新绑定；前端保留待查记录、原键与核对入口并稍后恢复 |
| **F07** | `EntryReplayAndRedisRecoveryTest` + `CampaignQueueTest` | 模拟 `campaign-redis` 丢数据暂停→安全换代重建、旧代封禁、新旧实例接管、Redis 监控采样故障注入（独立 5s Pipeline 调度） | 重建仅恢复 `RESERVED`/`SOLD` 占位且历史持久释放可查；Redis 监控 Pipeline 采样独立于 `findOrphans()`，采样失败仅记指标并保留上次监控值与时间戳，**绝不触发活动暂停** |
| **F08** | `ReservationRecoveryStageDTest` (6/6) + `OrderBatchLookupV2Test` (2/2) + `CampaignOrdersBatchV2ProtocolTest` (3/3) + `CampaignReservationsTest` (18/18) | 漏 `PAID`/漏 `CLOSED` 事件、批查超时/缺项/重复/非法状态、`ORDER_OWNER_MISMATCH`、旧版 Order 返回 404/405/501、事件先到/绑定先到/终态先落库并发竞态、多实例 `SKIP LOCKED` 跳过 64/20 行、可控时钟推进 | 绝不将超时或不支持误判为 `NOT_FOUND`；404/405/501 受限单查回退；25%/50%/25% 三类配额与借用均衡；`EXPLAIN` 实测三类查询及最老逾期 `LIMIT 1` 均走 `ix_reservation_recovery_kind` 零 filesort；恢复 1s 扫描零全表聚合（存量统计拆至 20s 非阻塞预算，繁忙即跳过）；漏终态事件由已绑复查兜底收敛 |
| **F09** | `PaymentAndCloseF09Test` (2/2) + `PaymentConcurrencyTest` (6/6) + `OrderExpiryTest` (14/14) + `ReconciliationStageETest` (3/3) + `ReconciliationTest` (5/5) | 重复支付通知、重复发放、取消与支付竞争、关单后迟到支付、待支付/未支付关闭缺支付单（原拆箱 NPE 边界）、单行对账异常与 A↔B 跨系统错绑互换 | 重复支付/发放幂等；关单后迟到款不重开不误发，落 `order_exception(PAYMENT_AFTER_CLOSE)` 含渠道交易号/金额/处置状态并生成 `MANUAL` 对账单；消除拆箱 NPE；单行异常登记后继续推进游标；批量内存关联校验 7 维字段捕获 A↔B 互换且零新增逐笔 RPC |
| **F10** | `StageEConfigAndF10InterleavingTest` (2/2) + `PurchaseTimelineObservabilityTest` (1/1) + `OutboxMetricsStageETest` (1/1) | 两场活动（`REDIS_MQ` + `MYSQL`）叠加普通购买、查单、关单按固定交错顺序执行；验证 `AI_MQ_THREADS_CAMPAIGN_CONFIRM` 接入与未来定时 Outbox 排除 | 两场活动与普通订单零串单，四库时间线与账本逐笔一致，线程参数真实生效，未来定时 `next_send_at > now` 不计入到期积压 |

---

## 3. G02 全量回归精确统计（执行数与跳过数透明披露）

所有后端验证均在独立临时 Docker `mysql:8.0`（`01..41` 增量迁移连续双跑验证幂等）与 `redis:7.4.10-alpine` 容器上运行，结束后自动销毁容器无状态残留。

### 3.1 后端 Java 模块（7 模块合计：**361 条已执行 / 0 失败 / 0 错误 / 5 条显式跳过**）

| 模块 | 测试类明细 | 已执行 | 失败/错误 | 跳过 | 跳过项及原因 |
|---|---|---:|---:|---:|---|
| `lingcanvas-outbox-framework` | `LocalEventsBatchClaimTest`(3)、`OutboxMetricsStageETest`(1)、`OutboxRelayTest`(19) | **23** | 0 / 0 | 0 | 无 |
| `lingcanvas-ai-trade` | `CatalogCacheTest`(16)、`TradeMessagesTest`(11)、`CatalogRedisTest`(**8**，`AI_CATALOG_REDIS_TEST=true` 真实 Redis `16389`) | **35** | 0 / 0 | 0 | 无 |
| `lingcanvas-ai-campaign-service` | `CampaignConfirmationFaultIsolationTest`(17)、`CampaignOrdersBatchV2ProtocolTest`(3)、`CampaignQueueTest`(44)、`CampaignReservationsTest`(18)、`EntryReplayAndRedisRecoveryTest`(3)、`FaultInjectionHarnessTest`(4)、`PurchaseHistoryTest`(3)、`PurchaseReplayTest`(1)、`PurchaseTimelineObservabilityTest`(1)、`ReservationRecoveryStageDTest`(6)、`StageEConfigAndF10InterleavingTest`(2) | **102** | 0 / 0 | **5** | 1 条：`CampaignReservationsTest#tenThousandUsersCompeteForOneThousandUnits`（`AI_CAMPAIGN_LOAD_TEST=true`，属 H 阶段压测，开发期按规跳过）；4 条：`InfrastructureTest`（需 `AI_V0_TEST=true` + 完整 RocketMQ 5.2.0 `18081` 代理与探针 Topic，列为 G03 QA 冒烟项） |
| `lingcanvas-ai-order-service` | `OrderBatchLookupV2Test`(2)、`OrderExpiryTest`(14)、`PaymentAndCloseF09Test`(2)、`PaymentLookupTest`(3) | **21** | 0 / 0 | 0 | 无 |
| `lingcanvas-ai-pay-service` | `PaymentConcurrencyTest`(6) | **6** | 0 / 0 | 0 | 无 |
| `lingcanvas-ai-creation-service` | 常规 17 个测试类（含 `CreationTaskTest` 87、`ReconciliationStageETest` 3、`ReconciliationTest` 5 等共 173 条）+ `GrantConcurrencyTest`(**1**，`AI_V0_TEST=true` 真实 MySQL `13316`) | **174** | 0 / 0 | 0 | 无 |
| `lingcanvas-rocketmq-framework` | 无独立 `src/test` 单测；编译与发布包审查通过，行为覆盖于 `StageEConfigAndF10InterleavingTest` 与 `OutboxRelayTest` | **0** | 0 / 0 | 0 | 实时 Broker/Proxy 端到端链路留待 G03 QA 冒烟（`InfrastructureTest` + `Test-Trade.ps1`） |
| **后端合计** | — | **361** | **0 / 0** | **5** | 均已显式登记，无隐瞒跳过 |

### 3.2 前端、Python 工具与功能脚本核验

| 验证项 | 执行命令 / 方式 | 结果 | 说明与清理 |
|---|---|---|---|
| **前端单元测试** (`lingcanvas-web`) | `npm.cmd test -- --run` | **17/17 文件，118/118 通过** | 含 `uncertainPurchaseRetry.spec.ts` (3/3) |
| **前端类型检查** (`lingcanvas-web`) | `npx.cmd vue-tsc --noEmit` | **0 错误** | 无类型退化 |
| **Stage F + Pre-H 工具单测** (`scripts/ai/tests`) | `python -B -m unittest discover -s scripts/ai/tests -v` | **17/17 通过** | 覆盖 F11/F12/F13、60 秒虚拟时钟即时查单与末窗排空、全部 4 组审查反例、3 版本 SQL 对齐、先检后删隔离门禁及 10 制品构建核验；`__pycache__` 已清零 |
| **Compose 离线渲染核验**（Profile L & Profile P） | `Prepare-LoadTestStack.py reset --dry-run`（真实 `docker compose config --format json`） | **PASS** | 验证 Profile L（`compose.yaml + compose.isolated.yaml`，`--profile auth --profile ai`）与 Profile P（`compose.yaml + compose.production.yaml + compose.isolated-prod.yaml`）零端口冲突、零卷泄漏；验证裸 `compose.yaml` 与错误版本 SQL 目录均在 `down -v` 前退出码 2 拦截 |
| **Schema 约束核验** (`Test-Schema.ps1` 全部 7 项) | 真实 MySQL 8.0（双跑 `01..41` 后事务内执行并 `ROLLBACK`） | **7/7 PASS** | 验证普通单双未发支付、同活动同用户双配额(1062)、负库存(3819)、账户失衡(3819)、重复发放(1062)、隔离槽缺复核时间(3819)、无渠道提交支付(3819)；容器已销毁 |
| **活动准入 Lua 核验** (`Test-CampaignAdmission.ps1`) | 真实 Redis 7.4.10 `SCRIPT LOAD` + `EVALSHA` 突发/补给/双键隔离 | **PASS** | `campaign-admission.lua` 突发(3/5, 2/4)、2.4s 补给与独立键隔离通过；容器已销毁 |
| **完整 Compose + RocketMQ 端到端冒烟**（`Test-Trade.ps1` / `Test-DeadLetter.ps1` / `Test-OutboxFailure.ps1` / `InfrastructureTest`） | 要求 Docker Linux 引擎 + PowerShell 7.2+ + 运行中隔离 Compose 栈（全部脚本均已参数化支持 `-ComposeFile` / `-EnvFile` / `-Project` / `-GatewayPort` / `-CreationPort`） | **G03 必过首关** | 本开发机仅装 Windows PowerShell 5.1 且 Pre-H 复核期间 Docker Desktop Linux 引擎未启动，故未执行真实 RocketMQ 完整栈冒烟；注意 `InfrastructureTest` 须同时设置 `AI_V0_TEST=true` 与 `AI_DLQ_TEST=true` 才覆盖全部 4 条用例（含死信重放）。所有脚本已完成语法检查并参数化隔离，QA 在 G03 启动隔离栈后第一时间补跑通过方可进入 H01 |

---

## 4. 环境依赖、迁移回退与双套配置核验

### 4.1 独立压测机软件依赖

- **构建与服务**：JDK 17（`17.0.3+`）、Maven `3.9+`、Docker Engine + Docker Compose v2。
- **压测与统计脚本**：Python `3.10+`（全部脚本仅依赖 Python 标准库，无需 `pip install`）。
- **端到端冒烟与运维脚本**（`scripts/ai/*.ps1`）：PowerShell `7.2+`（`pwsh`）。
- **前端校验（可选）**：Node.js `20+`。

### 4.2 数据库迁移顺序与回退纪律

1. **初始化顺序**（隔离新库自动由 `docker-entrypoint-initdb.d` 按文件名顺序执行，或由 `Prepare-LoadTestStack.py reset` 自动注入）：
   - `01-campaign.sql` → `02-order.sql` → `03-pay.sql` → `04-creation.sql` → `05-local-auth.sql` → `06-local-catalog.sql` → `07`～`41` → `local-offers.sql`。
   - 新增的 3 份 V9.2 迁移均经真实 MySQL 8.0 连续执行两次验证幂等：
     - [39-campaign-confirm-quarantine.sql](../sql/ai/39-campaign-confirm-quarantine.sql)：新建独立表 `ai_campaign_db.campaign_confirmation_exception`。
     - [40-reservation-recovery-kind-index.sql](../sql/ai/40-reservation-recovery-kind-index.sql)：`campaign_reservation` 新增 `VIRTUAL` 生成列 `recovery_kind` 与覆盖索引 `ix_reservation_recovery_kind`。
     - [41-campaign-confirm-replay-lifecycle.sql](../sql/ai/41-campaign-confirm-replay-lifecycle.sql)：为异常隔离表幂等补齐重放审计列并扩展状态允许 `EXPIRED`。
2. **滚动升级与安全回退**：
   - 升级顺序：先应用 `39..41` 迁移并升级 `order-service`（保留旧 `/internal/orders/batch-lookup`），再升级 `campaign-service`（切换到 `batch-lookup-v2`，遇 404/405/501 自动受限单查回退）。
   - **禁止动作**：回退任何版本时**严禁删除业务事实表、`consumed_event`、`outbox_event`、`campaign_confirmation_exception` 或 `recovery_kind` 列**；禁止在活动进行中切换扣库模式（`REDIS_MQ` ↔ `MYSQL`）；切回旧版 Lua 前须三份脚本同步回退并按 V8 规格安全换代重建；调整 `AI_CAMPAIGN_CONFIRM_MAX_BATCH` 前须等在途事务结束并核对未 ACK 消息。

### 4.3 双套配置差异、严格落盘、资源配额、网关限额与时钟同步

完整脱敏 `docker compose config` 渲染快照见 [v92-e03-config-audit.md](v92-e03-config-audit.md)，多版本与 6 档位切换见 [v92-f13-build-and-switch-playbook.md](v92-f13-build-and-switch-playbook.md)。

- **严格落盘（禁止为提速降级）**：
  - MySQL 8.0：`innodb_flush_log_at_trx_commit = 1`（默认严格落盘）、`innodb_buffer_pool_size = 512M`、`innodb_log_file_size = 256M`、`innodb_io_capacity = 2000/4000`、`max_connections = 300`。开跑前执行：
    ```sql
    SHOW VARIABLES WHERE Variable_name IN ('innodb_flush_log_at_trx_commit','sync_binlog','time_zone','system_time_zone');
    ```
  - RocketMQ 5.2.0（[broker.conf](../deploy/ai/broker.conf)）：`flushDiskType=SYNC_FLUSH`、`autoCreateTopicEnable=false`、`defaultTopicQueueNums=2`。
  - 活动专用 Redis（`campaign-redis`）：`--appendonly yes --maxmemory 128mb --maxmemory-policy noeviction`（物理独立于通用缓存 `redis`，严禁混用）。
- **单实例资源配额（`compose.yaml` vs `compose.production.yaml`）**：
  - `gateway`：`4 vCPU / -Xms64m -Xmx512m`；`campaign`：`4 vCPU / -Xms64m -Xmx512m`（DB 池 本地 `24` / 发布 `5`，单活动并发 本地 `2` / 发布 `1`，确认线程 `3`，Outbox 本地 `4 槽/批 32/200ms` vs 发布 `1 槽/批 8/2000ms`）；`order`：`4 vCPU / -Xms64m -Xmx512m`（DB 池 `16`，建单线程 本地 `16` / 发布 `0(SDK默认20)`，Outbox 本地 `4` / 发布 `1`）；`pay`：`2 vCPU / -Xms64m -Xmx384m`（DB 池 `5`，`AI_MOCK_PAYMENT=true`）；`creation`：`2 vCPU / -Xms64m -Xmx384m`（DB 池 `5`，`AI_RECONCILIATION_ENABLED=false`、`AI_OPS_WRITES_ENABLED=false`）。
  - RocketMQ：`namesrv` `2 vCPU / 128-256m`，`broker` `2 vCPU / 384-512m`，`proxy` `2 vCPU / 128-384m`。
- **网关限额（`gateway` Sentinel 与 `edge.conf.template`）**：
  - `AI_GATEWAY_PURCHASE_QPS=300`、`AI_GATEWAY_STATUS_QPS=300`、`AI_GATEWAY_PAYMENT_QPS=100`、`AI_GATEWAY_CANCEL_QPS=100`、`AI_GATEWAY_SHARED_ASSET_QPS=10`。
  - 发布边缘 Nginx（[edge.conf.template](../deploy/ai/edge.conf.template)）阻断 `/internal/*` 与 `/actuator/*`（返回 404），`client_max_body_size 1m`。
- **时钟同步要求**：
  - 所有数据库容器配置 `TZ=UTC`，JDBC 连接串强制 `serverTimezone=UTC`，业务超时与恢复调度统一使用数据库 `UTC_TIMESTAMP(3)`。压测机宿主机与容器须保持 NTP 同步，且压前验证宿主机与 MySQL 容器时间差 `<= 50ms`。
- **预热与轮间彻底复位**：
  - 每轮 A/B 前必须使用独立项目名与独立卷前缀执行 `Prepare-LoadTestStack.py reset`，并运行 `Prepare-LoadTestStack.py preflight` 确认零污染（退出码 `0` 才允许开跑，任何残留返回退出码 `2`）。
  - 每轮正式计时前在相同条件下完成等量预热并单独记录预热轮，**禁止在共享环境手工清表复用旧卷**。

---

## 5. G03 QA 接收冒烟与 H01～H06 逐场命令手册

### 5.1 G03 接收与功能冒烟（干净目录执行，通过后回填接收表）

```powershell
# 1. 从远端干净克隆并创建三版本隔离 worktree
git clone <REMOTE_URL> lingcanvas-qa && cd lingcanvas-qa
git worktree add ../wt-benchmark-a ea16206
git worktree add ../wt-control-b-only fdd42f7
git worktree add ../wt-candidate-b <CANDIDATE_B_HEAD_SHA>

# 2. 使用统一工具构建并核验全部 10 个普通发布包（零故障注入类、内嵌库 0 差异、核对 classes_sha256）
python -B scripts/ai/Verify-ReleaseArtifacts.py --worktree ../wt-candidate-b --variant candidate-b --build --clean --threads 3 --out candidate-b-artifacts.json
python -B scripts/ai/Verify-ReleaseArtifacts.py --worktree ../wt-benchmark-a --variant benchmark-a --build --clean --threads 3 --out benchmark-a-artifacts.json

# 3. 校验压测与核验工具离线单测（须 17/17 全部通过）
python -B -m unittest discover -s scripts/ai/tests -v

# 4. 复制 deploy/ai/isolated.env.example 到仓库外（填随机 64 位十六进制密钥与 LC_WORKTREE_DIR），执行先检后删复位启动
$testProject = "v92-g03-smoke"
$testEnv = "/path/outside/repo/g03-smoke.env"
$composeFiles = @("deploy/ai/compose.yaml", "deploy/ai/compose.isolated.yaml")
python -B scripts/ai/Prepare-LoadTestStack.py reset `
  --project $testProject --variant candidate-b `
  --compose-file deploy/ai/compose.yaml --compose-file deploy/ai/compose.isolated.yaml `
  --env-file $testEnv --sql-dir "../wt-candidate-b/sql/ai"

# 5. 在 PowerShell 7.2+ 中指向同一隔离测试栈执行全部端到端功能冒烟：
pwsh -NoProfile -File scripts/ai/Test-Schema.ps1 -ComposeFile $composeFiles -EnvFile $testEnv -Project $testProject
pwsh -NoProfile -File scripts/ai/Test-CampaignAdmission.ps1 -ComposeFile $composeFiles -EnvFile $testEnv -Project $testProject
pwsh -NoProfile -File scripts/ai/Test-Trade.ps1 -ComposeFile $composeFiles -EnvFile $testEnv -Project $testProject -GatewayPort 26085 -CreationPort 26104
pwsh -NoProfile -File scripts/ai/Test-OutboxFailure.ps1 -ComposeFile $composeFiles -EnvFile $testEnv -Project $testProject
# 另在标准端口或配置对应端点下同时启用 AI_V0_TEST=true 与 AI_DLQ_TEST=true 执行 InfrastructureTest（全部 4 条用例，含死信重放）：
#   $env:AI_V0_TEST='true'; $env:AI_DLQ_TEST='true'; mvn test -pl lingcanvas-ai/lingcanvas-ai-campaign-service -Dtest=InfrastructureTest
# 6. 核对 docker compose config 脱敏快照、MySQL innodb_flush_log_at_trx_commit=1、Broker SYNC_FLUSH 与 UTC 时钟偏移 <= 50ms
```

### 5.2 H01～H06 逐场执行入口、预期输出与恢复动作

所有压测轮次开始前先执行 `Prepare-LoadTestStack.py reset --variant <benchmark-a|control-b-only|candidate-b> --sql-dir <worktree>/sql/ai` + `preflight`，结束后**先导出原始 JSON、指标与日志快照，再停用上轮栈**：

| 场景 | 执行目标与核心命令（使用 `deploy/ai/compose.yaml` + `deploy/ai/compose.isolated.yaml` 与隔离 `.env`） | 预期输出与回传重点 | 故障/异常恢复动作 |
|---|---|---|---|
| **H01** | **A/A 波动基线 + AB/BA 正式对照 + 观测开销**：先在 Benchmark A（`ea16206`，`--variant benchmark-a`）各档（100/150/200 QPS × 30s）各跑 `>= 5` 对 A/A，再在 Candidate B（默认 `MAX_BATCH=32`，`--variant candidate-b`）与 Benchmark A 之间交替 AB/BA 各 `>= 5` 对；另按 [v92-f13-build-and-switch-playbook.md](v92-f13-build-and-switch-playbook.md#L94) 做三层观测开关单变量对照。<br>`python -B scripts/ai/Test-CampaignLoad.py --compose-file deploy/ai/compose.yaml --compose-file deploy/ai/compose.isolated.yaml --env-file $testEnv --project $testProject --gateway-port $gwPort --campaign-port $campPort --mode REDIS_MQ --arrival-rate <100\|150\|200> --duration 30 --workers <64\|96\|128> --lookup-qps 200` | 每轮原始 JSON（须显式包含 `ledger_ok: true`）+ `Summarize-LoadPairs.py --historical docs/ai-v91-loadtest-raw.json --aa aa.json --ab ab.json --out h01-summary.json`；缺核心指标/缺 A/A/缺核账将自动判 `INSUFFICIENT_DATA_*`；三层观测开销差异 | 若 `preflight` 报污染（退出码 2）或某轮失衡，整对作废、保存故障快照后重建新卷重跑 |
| **H02** | **事务批量分档快筛（固定 `PULL_SIZE=32`）**：对照 Benchmark A、Control B-only（`fdd42f7`，`--variant control-b-only`）与 Candidate B；将 `AI_CAMPAIGN_CONFIRM_MAX_BATCH` 依次切至 `32 / 24 / 16 / 8` 各跑 2～3 轮快筛（`4` 和 `1` 仅诊断；全单条对照须同步设 `AI_CAMPAIGN_CONFIRM_RETRY_BATCH=1`），并复现第 17 条异常、预算耗尽与提交边界 | 逐档成功提交数、批量分布、锁等待（并行运行 `Sample-DbLocksAndOutbox.py --compose-file deploy/ai/compose.yaml --compose-file deploy/ai/compose.isolated.yaml --env-file $testEnv --project $testProject --interval-ms 1000 --duration-seconds <轮次时长> --out locks.json`）、`rollback.first.impact`、`rollback.total.impact`、恢复用时与正常四项指标 | 切换档位后核对启动日志生效参数；演练结束后切回 `32` / `4` 并重建栈 |
| **H03** | **边界与隔离压测**：分别测少库存、售罄、队列满、实时查单（100 / 200 QPS `--segmented --live-poll-qps`）、多场并发、普通业务对照组、默认 `10,000` 占位上限边界 | 实发量、429/503 分因、主库读取、`ai.campaign.replay.verifications`、`ai.campaign.lookup.requests`、占位内存与无抢购对照组对比 | 若触达 10,000 占位或内存上限，记录保护性拒绝后重建隔离栈；禁止混测多场累计冒充单场能力 |
| **H04** | **带压故障演练（F01～F10 + Broker 短时中断）**：在隔离栈每次仅注入一种故障（含真实 OS 强杀用 Fault-Test Build，严禁与正常性能轮混用） | 故障起止 UTC 时间、故障前后快照、重投/隔离/补偿指标、逐笔账本去向与仍需人工处置清单 | 单一故障完成后须等待补偿与核账收敛、导出脱敏证据（可用 `Inspect-PurchaseTimeline.py` 还原样本时间线），再清栈进入下一个故障 |
| **H05** | **混合支付与长稳压测**：先用 `Prepare-LoadTestStack.py budget` 校验容量预算（100 QPS × 180s → 100 QPS × 30m 18万单 → 150 QPS × 30m 27万单，先纯建单，再 60% 支付 / 20% 取消 / 20% 自然到期，末笔后观察 `>= 15m`）：<br>`python -B scripts/ai/Test-CampaignLoad.py --compose-file deploy/ai/compose.yaml --compose-file deploy/ai/compose.isolated.yaml --env-file $testEnv --project $testProject --gateway-port $gwPort --campaign-port $campPort --mode REDIS_MQ --segmented --arrival-rate <100\|150> --duration 1800 --window-seconds 60 --workers <64\|96> --seed 20261229 --live-poll-qps 200 --live-poll-workers 16 --pay-ratio 0.6 --cancel-ratio 0.2 --natural-expiry-ratio 0.2 --terminal-qps <100\|150> --terminal-workers 8 --post-load-observe-seconds 900 --require-natural-expiry-converged --max-holds-limit <扩容值> --allow-exceed-max-holds --output-jsonl "$evidenceDir/h05.jsonl"` | 建单总数、动作覆盖率（`coverage.unassigned_orders=0`）、实际动作比例、同单支付到账样本数（`fulfillment.paid_and_granted >= 1,000`）、同单 `fulfillment.paid_to_grant_ms` P99（目标 `<= 3s`）、`paid_to_sell_ms` / `paid_to_fulfilled_ms`、末段连续 3 个 5 分钟无持续净积压、最老未绑单 `< 30s`、自然到期收敛断言与逐笔核账，并回填 [v92-d03-recovery-capacity.md](v92-d03-recovery-capacity.md#L50) 实测列 | 若出现活动暂停或积压持续上升，保留数据库/Redis/Outbox/锁采样快照，勿清库，按计划转入 I01 定位 |
| **H06** | **双配置复验与最终候选冻结**：分别在 Profile L（`compose.yaml + compose.isolated.yaml`）与 Profile P（`compose.yaml + compose.production.yaml + compose.isolated-prod.yaml`）复验基准、混合与恢复场景；冻结入选配置并按 H01 正式配对要求直对 Benchmark A | 分配置给出通过/失败/未定、脱敏 `docker compose config` 快照与全部异常清单，汇总报告转入 I01 | 任何未通过项不得自动发布；若环境或参数与 H01 不等价，标为无效轮次并按同条件补跑 |

### 5.3 结果回传位置与格式要求

- **回传目录约定**：请独立测试人员将全部脱敏原始 JSON、成对统计报告、`preflight.json`、`docker compose config` 快照、锁与 Outbox 采样 CSV/JSON 及异常样本归档至仓库外测目录 `docs-2/qa-reports/v92-h-<YYYYMMDD>/`（或通过项目负责人指定归档路径提交），并严禁包含任何真实密码、令牌或私密凭据。
- **每轮必填回传模板**：严格沿用 [v92-execution-plan.md](v92-execution-plan.md#L169-L179) 中的 7 行标准模板，同时回填 [v92-d03-recovery-capacity.md](v92-d03-recovery-capacity.md#L50-L62) 的恢复实测表。

### 5.4 G03 接收回执（由独立测试人员在完成冒烟后填写）

```text
接收人 / 接收日期 (UTC) / 测试机硬件与 OS 规格：____
检出提交号：Benchmark A = ea16206 | Control B-only = fdd42f7 | Candidate B = ____
发布 10 个 JAR `classes_sha256` + `SHA-256` 核验 & 零故障注入类 & 内嵌库 0 差异确认（`Verify-ReleaseArtifacts.py`）：____
G03 功能冒烟结果（Test-Schema / Test-CampaignAdmission / Test-Trade / Test-OutboxFailure / Test-DeadLetter / InfrastructureTest[AI_V0_TEST+AI_DLQ_TEST]）：____
严格落盘核验（innodb_flush_log_at_trx_commit=1 / SYNC_FLUSH / campaign-redis AOF+noeviction / UTC 时钟偏移）：____
隔离环境配置快照归档路径：____
接收结论（通过进入 H01 / 退回 G02 补齐原因）：____
```
