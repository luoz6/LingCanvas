# V9.1 问题逐项复核与 V9.2 外测准入建议

复核日期为 2026-12-30。审查范围为 [V9.1 问题清单](v91-issues-summary.md) 的 18 项及第九节补充意见、`ea16206..5668240` 的差异、[交接包](v92-g02-qa-handoff.md)和本地留存制品。

**建议暂缓 H 阶段正式压测，先退回 G02 修正交接工具与制品，再做 G03 隔离冒烟。** 远端 main 已指向 `5668240e29bf9b3b7a21c4ad12953601de2c42e4`。它相对 `839f082` 只更新两份文档。源码已包含重要修复，但照现有说明会出现构建成功却没有服务包、测试栈不完整、核账或统计错误放行等问题。没有发现需要重新推送同一份业务源码的理由。

## 一、先处理会影响安全或结论的交接问题

### 1. 构建命令漏选子模块，交接包登记的 Order 和 Pay 是旧包

在空目录解出 `git archive 5668240`，使用本机已缓存的 Maven 依赖离线复跑。原命令 `mvn -o -pl lingcanvas-ai -am package -DskipTests` 只构建根项目和聚合 POM，退出码 0，产出 **0 个 JAR**。原有 target 目录会掩盖这个问题。交接脚本对空列表执行 ForEach-Object 也不会报错。见[交接包第 5.1 节](v92-g02-qa-handoff.md#L139)和[聚合模块](../lingcanvas-ai/pom.xml#L12)。

我在同一份干净源码显式选中七个应用及其依赖，成功构建 7 个 AI 模块和 3 个 Server 模块的非源码 JAR。下面是本次用过的命令，首次联网取依赖的机器去掉 `-o`。

```powershell
mvn.cmd -o -Pai -T 3 -pl ':lingcanvas-gateway-service,:lingcanvas-base-data-service,:lingcanvas-user-service,:lingcanvas-ai-campaign-service,:lingcanvas-ai-order-service,:lingcanvas-ai-pay-service,:lingcanvas-ai-creation-service' -am package -DskipTests
```

原本机 7 个 AI JAR 的 SHA-256 全部匹配 G02 表格。独立重建后，7 个文件的整体摘要都不同，因此进一步按类路径逐个比较了业务类字节和内嵌依赖。两批包均未命中交接文件列出的故障注入类名模式。

| 模块 | 原登记制品与干净重建结果 | 对外测的影响 |
|---|---|---|
| Order | 原包 18 个业务类，重建 19 个，按路径并集有 10 个不同或缺失。原包缺少 `batch-lookup-v2`、`ai.order.paid.to.fulfilled` 和迟到款处置标记 | [恢复服务](../lingcanvas-ai/lingcanvas-ai-campaign-service/src/main/java/com/lingcanvas/ai/campaign/ReservationRecovery.java#L418)遇到旧接口会回退受限单查，失去批量查单效果，支付观测也不全 |
| Pay | 14 个业务类中 9 个不同，原包缺少 `ai.pay.stage` | 无法复核新版支付分段指标 |
| Order / Pay 内嵌库 | 两个原包内的 Trade、Outbox、RocketMQ 与重建版分别有 19、17、1 个类不同或缺失 | 即使单独检查三个框架包也无法证明服务实际加载了它们 |
| Campaign、Creation、Trade、Outbox、RocketMQ | 各包自身的项目类字节一致 | 整包摘要不同本身不足以定性为业务代码不同 |

应在每个干净版本目录构建，校验预期文件名集合、内嵌依赖、版本特征与故障类，缺一个就中止。为实际用于部署的同批产物重新登记摘要。不同构建机之间若要求整包逐字节相同，需先固定可复现构建条件。保留原始交接记录，避免将重建结果混入旧报告。

### 2. 复位先删卷后检查，当前说明无法直接启动隔离栈

- [复位执行顺序](../scripts/ai/Prepare-LoadTestStack.py#L611)只先检查项目名，随后执行 `down -v`，直至启动后才检查卷和端口。[基础 Compose](../deploy/ai/compose.yaml#L406)显式命名数据卷，未设置前缀时仍指向共享名称。指定不同项目名不能保证隔离。**本次未执行删卷命令。** 应在任何停服或删卷前渲染配置，核实所有挂载和既有卷的归属、独立前缀、项目、端口及目标版本，无法核实时中止。
- 仅执行 `docker compose config --format json`。按工具的 `--profile ai`，即使将 `LC_VOLUME_PREFIX` 与项目都设为 `v92-audit`，仍得到 7 个默认端口冲突和 `MISSING_VOLUME_DEFINITION:canal-cursor`，且没有 gateway。端口写死在 YAML，gateway 属于 [auth](../deploy/ai/compose.yaml#L175)，canal 属于 cdc。应提供实际可渲染的独立端口覆盖，启用所需服务，按已启用服务验证卷。Profile P 还需支持多文件叠加和独立访问入口。
- [正常初始化](../scripts/ai/Start-Infrastructure.ps1#L20)会创建五个数据库账户并授权，reset 的建库、建 Topic 路径未包含这一步。干净卷还需核对 Broker 卷权限、探针组及服务就绪。现有 [Test-Trade](../scripts/ai/Test-Trade.ps1#L4) 等脚本固定使用本地文件或端口，包含停启 campaign-redis 的动作。要让所有冒烟脚本使用相同隔离项目和端口后再运行。
- [InfrastructureTest](../lingcanvas-ai/lingcanvas-ai-campaign-service/src/test/java/com/lingcanvas/ai/campaign/InfrastructureTest.java#L107) 的死信测试另需 `AI_DLQ_TEST=true`，且会生成 EventId、BizId 后调用 Test-DeadLetter。只启用 `AI_V0_TEST` 会漏测。以最终报告中的实际用例和跳过原因核对。

### 3. 三个对照版本的迁移和污染检查没有对齐

[种子清单](../scripts/ai/Prepare-LoadTestStack.py#L81)固定执行 01–41 和 local-offers，且取自脚本所在目录。[预检 SQL](../scripts/ai/Prepare-LoadTestStack.py#L440)固定查询第 39 号迁移才有的异常表。基准 A 应止于 38，B-only 应止于 39，候选 B 才到 41。用候选版工具复位所有版本会改变对照库，按原版库直接预检又可能缺表。应显式输入版本和 SQL 根目录，核验种子清单及实际表结构，按版本检查。B-only 原始版本未含后续 1062 拆分修复。

[Broker 实时采集](../scripts/ai/Prepare-LoadTestStack.py#L479)只统计部分 Topic 偏移差，消费积压和延时残留直接写 0，未采集刷盘方式。[判定逻辑](../scripts/ai/Prepare-LoadTestStack.py#L246)允许部分证据缺失。应实读或明确标记未核验，禁止把未知当零。

### 4. H05 混合负载并未按请求完成时间持续查单

[分段引擎](../scripts/ai/campaign_load_engine.py#L245)先提交整窗，再按提交顺序读回结果，于第 314 行触发查单。离线使用虚拟时钟、60 条立即成功的模拟返回，第一条在第 0 秒提交，到第 59 秒才触发回调。该结果反映脚本调度延迟，未向服务发送请求。

[混合脚本](../scripts/ai/Test-CampaignLoad.py#L1109)只给观察到可支付的订单分配动作，建单排空后立即停查。最后一窗可能漏掉大量订单。[动作比例](../scripts/ai/campaign_load_engine.py#L698)分母为已分配数，即使显示 60/20/20，也不代表覆盖全部建单。应按完成顺序即时入队、在停止前核清待查清单，报告建单数、已分配数、未分配原因和实际成功率。分窗安装会话耗时也要从正式计时中分离或提前完成。

支付 HTTP 成功数只代表接口结果。现有 [单笔时间线](../scripts/ai/Inspect-PurchaseTimeline.py#L184)能算 PAID 到算力入账，分段汇总还缺全量同单时间差分位数。应使用订单 paid_at 和同单 GRANT 流水时间计算 P50/P95/P99，单列未到账和异常，另报库存 SOLD 及订单履约回执。按计划每档至少 1,000 笔有效支付样本，入账 P99 暂定不超过 3 秒。

### 5. 核账和性能汇总会错误放行

下表为本次对现有 Python 函数的离线反例。它们证明验收工具存在缺口，不能据此推断线上已丢单。

| 输入 | 实际返回 | 修正后的验收要求 |
|---|---|---|
| 202 已受理，MySQL 购买记录存在且 intent 为 CONFIRMED，缺预占、订单和流水，库存仍为 1/1 | `ok=True`，建单 0 | 对应模式下每条受理必须有合法完整去向。拒绝无订单，确认有预占和订单，未决单独列出 |
| 订单仍 PENDING_PAYMENT，预占 RESERVED，未分配终态动作，开启自然到期收敛要求 | `ok=True`，自然到期分母 0 | 以全部应覆盖订单核对分配，未分配和未收敛不能静默通过 |
| 支付 PAID、订单 CLOSED，无发放、无预占 | `ok=True` | 明确报告迟到款或关联异常，核实人工处置单及库存结果 |
| 5 对只有档位、编号、顺序的空 A/B 数据，无 A/A | 四项均 `NO_DATA`，总判定却为 `PASS_NON_REGRESSING` | 缺核心指标、有效 A/A、有效对数、同档条件或核账证明时判数据不足 |

对应代码为[逐笔校验](../scripts/ai/campaign_load_engine.py#L805)、[默认值](../scripts/ai/Summarize-LoadPairs.py#L153)与[总判定](../scripts/ai/Summarize-LoadPairs.py#L302)。建议把四组反例加入工具测试并要求失败或明确未定。

## 二、V9.1 的 18 项逐条结论

“已补”指源码、契约或固定场景测试覆盖了原缺口。“部分”表示仍有实现或验证缺口。“待测”表示必须用对照数据判断。以下针对候选源码，不能直接套用到原登记的旧运行包。

| 编号 | 结论 | 具体改动和剩余问题 |
|---|---|---|
| P0-01 批量事务牵连 | 已补主要机制 | [确认消费](../lingcanvas-ai/lingcanvas-ai-campaign-service/src/main/java/com/lingcanvas/ai/campaign/CampaignConfirmation.java#L500)按活动、epoch、首投与重投分组，拉取与事务上限分开，默认首投 32、重投 4。过期、套餐、配额等业务拒绝可逐笔裁决。SQL 异常仍可能先回滚整批，再分别提交健康子批。首次影响没有消失。 |
| P0-02 失败隔离 | 部分 | [分类器](../lingcanvas-ai/lingcanvas-ai-campaign-service/src/main/java/com/lingcanvas/ai/campaign/ConfirmationFailureClassifier.java#L87)区分数据、锁、连接、提交未知和共享故障。可归因的单行错误在数据库健康时二分，默认最多 5 层、每个事务分组共享 12 次尝试。锁冲突最多 3 次并随机退避。数据库失联只停当前分组，消费循环仍可继续取下一组，未见全局暂停或熔断。H04 要测故障期间实际请求和重试放大。 |
| P0-03 毒消息 | 已补主要机制 | [异常台账](../lingcanvas-ai/lingcanvas-ai-campaign-service/src/main/java/com/lingcanvas/ai/campaign/CampaignConfirmationExceptions.java#L80)保存已核验事件号或消息号与摘要、错误、次数、责任人、审计号。独立事务可靠隔离后才 ACK。支持[受控重放](../scripts/ai/Replay-Outbox.ps1#L112)、解决、重隔离和过期。台账只存原文摘要，无法单靠台账还原畸形消息原文。 |
| P0-04 宕机和重投 | 已补固定场景 | 消费去重与业务同一事务，提交未知时[回查去重与终态](../lingcanvas-ai/lingcanvas-ai-campaign-service/src/main/java/com/lingcanvas/ai/campaign/CampaignConfirmation.java#L947)。[强杀测试](../lingcanvas-ai/lingcanvas-ai-campaign-service/src/test/java/com/lingcanvas/ai/campaign/FaultInjectionHarnessTest.java#L59)覆盖提交前、提交后 ACK 前、部分 ACK 后。真实子 JVM 配合[文件消息通道](../lingcanvas-ai/lingcanvas-ai-campaign-service/src/test/java/com/lingcanvas/ai/campaign/FileBackedMessageChannel.java#L33)，仍需真实 Broker 重投、多实例和超窗验证。 |
| P1-01 权威边界 | 已补契约 | [规格](../docs/ai-v8-campaign-spec.md#L213)补入微批去重、锁顺序、拆批和围栏。Redis 控制准入，MySQL 决定库存、配额和预占，Outbox 与 MQ 传递事件，Redis 按持久记录重建。 |
| P1-02 入口两阶段 | 部分 | [入口](../lingcanvas-ai/lingcanvas-ai-campaign-service/src/main/java/com/lingcanvas/ai/campaign/PurchaseController.java#L121)在开放态优化冷读，同键冲突和提交未知合并查主库，区分持久释放与无主持有。[前端](../lingcanvas-web/src/views/CreditsView.vue#L622)保留未知结果的原键。[入口测试](../lingcanvas-ai/lingcanvas-ai-campaign-service/src/test/java/com/lingcanvas/ai/campaign/EntryReplayAndRedisRecoveryTest.java#L176)覆盖重试和重建。仍依靠补偿，真实故障切换、跨实例接管和网络分区待测。 |
| P1-03 T2 锁热点 | 待测 | 固定锁顺序、合并去重查询、同批一次条件扣库。[扣库后](../lingcanvas-ai/lingcanvas-ai-campaign-service/src/main/java/com/lingcanvas/ai/campaign/CampaignConfirmation.java#L1505)仍有预占、流水、意图、投影和 Outbox 写入。用[锁采样](../scripts/ai/Sample-DbLocksAndOutbox.py#L160)区分库存、桶、配额和后台竞争。未证明锁时间下降。 |
| P1-04 批量寻优 | 待测 | [配置](../lingcanvas-ai/lingcanvas-ai-campaign-service/src/main/java/com/lingcanvas/ai/campaign/CampaignConfirmation.java#L79)支持 1–32，H02 快筛 32/24/16/8，4/1 做诊断，原建议 64 未支持。首投设为 1 时重投仍独立用 4，若要全单条对照两者均需设 1。 |
| P1-05 绑单后重复扫描 | 已补主要机制 | [恢复任务](../lingcanvas-ai/lingcanvas-ai-campaign-service/src/main/java/com/lingcanvas/ai/campaign/ReservationRecovery.java#L183)把终态线索、未绑、已绑分为每页 16/32/16，可借用空余配额。待支付约 5 分钟或到期附近复查，关单中约 30 秒，加抖动与逾期退避，保留漏消息兜底。[批量查单](../lingcanvas-ai/lingcanvas-ai-campaign-service/src/main/java/com/lingcanvas/ai/campaign/ReservationRecovery.java#L418)校验归属，条件绑定防旧结果覆盖。需用新版 Order 验证实际分流。 |
| P1-06 恢复容量 | 部分 | [容量表](v92-d03-recovery-capacity.md#L40)给出每轮 8×64 与工作时长模型。在示例 50/20/30 分布和扫描耗时 0.6 秒假设下，150 QPS 约需 310 条/秒，接近假设能力 320 条/秒。H05 的 60/20/20 和纯建单均要重算，实测栏为空。 |
| P1-07 支付履约耗时 | 部分 | 增加 Pay、Order、SOLD、GRANT、回执计时，单笔时间线和分服务、主题的 Outbox 指标。旧包缺埋点，分段工具没有直接输出同单 PAID 到 GRANT 的全量 P99。CORE 队头阻塞仍是假设。 |
| P1-08 最终一致 | 部分 | [对账](../lingcanvas-ai/lingcanvas-ai-creation-service/src/main/java/com/lingcanvas/ai/creation/ReconciliationFacts.java#L109)核对订单、支付、购买、预占、流水和发放。关单后迟到款记录证据，进入人工处理，不重开订单。未验证退款和人工处置完成率，[发布示例](../deploy/ai/production.env.example#L65)默认关闭对账。 |
| P1-09 配置差异 | 待测 | 已接入确认线程配置、日志和卷前缀，形成[差异表](v92-e03-config-audit.md)。连接池、并发和 Outbox 默认仍不同，发布覆盖仍指定[模拟支付](../deploy/ai/compose.production.yaml#L76)。H06 需分环境复验，生产容量、多实例扩缩和共享库干扰无结论。 |
| P1-10 双 Redis 隔离 | 部分 | [重建测试](../lingcanvas-ai/lingcanvas-ai-campaign-service/src/test/java/com/lingcanvas/ai/campaign/EntryReplayAndRedisRecoveryTest.java#L376)覆盖活动 Redis 丢数据、暂停、重建及历史查回。仍缺通用 Redis、单边延迟、双故障、分区、内存满和 Lua 超时的带压证据。 |
| P1-11 覆盖面 | 部分 | 有 F01–F10 固定样本和 H01–H06 计划。G03 接收未签，缺真实 MQ 冒烟和带压结果。H03 的 200 QPS 实时查单需分段模式，普通模式上限 100。H04 的固定夹具不能替代真实在途流量故障。 |
| P1-12 指标口径 | 部分 | 已增加拉取、组、子批大小，提交、重试、回滚、牵连及 ACK 时间。[默认采集](../scripts/ai/Test-CampaignLoad.py#L215)仍以次数和批均值为主。还需导出批量分布、按成功单分摊的事务开销和逐单实际延迟，并区分实例累计锁等待。 |
| P2-01 代码分叉 | 部分 | 共用分类、隔离与部分写入逻辑，但[批量校验](../lingcanvas-ai/lingcanvas-ai-campaign-service/src/main/java/com/lingcanvas/ai/campaign/CampaignConfirmation.java#L1406)和[单条校验](../lingcanvas-ai/lingcanvas-ai-campaign-service/src/main/java/com/lingcanvas/ai/campaign/CampaignReservations.java#L74)仍独立维护。建议同一输入分别跑两条路径，对比拒绝码、库存、配额、流水和事件。 |
| P2-02 批量故障测试 | 已补主要用例 | [故障隔离测试](../lingcanvas-ai/lingcanvas-ai-campaign-service/src/test/java/com/lingcanvas/ai/campaign/CampaignConfirmationFaultIsolationTest.java#L110)覆盖 30 条中第 1、17、30 条过期、坏快照、真实 1062，以及预算耗尽、重叠投递、同用户、异常消息、ACK 失败和重放。固定样本表明单坏行可隔离且其余 29 条成功，不能据此推算带压恢复时间。 |

### 第九节新增线索

桶锁及 Order CORE 队头阻塞都有采样入口，还没有因果证据。JDBC 未直接开启批量改写，更新计数不明确时回滚并转逐条验证，仍需测真实执行形态。15 秒不可见窗口已增加按句柄续期，超长事务及实际 Broker 行为待测。跨 epoch 先分组，已终态合法消息幂等完成，仍排队的受围栏约束。双 Redis 的卷应以叠加后的实际配置核对。

## 三、复核证据及建议放行顺序

- 本次联网只核对 Git 远端引用。留存 Surefire XML 汇总为 366 条记录，执行 361，跳过 5，失败和错误均为 0。对应 6 个有报告的模块，另有 RocketMQ 框架制品。跳过的 5 条记录含 1 条受开关保护的竞争压测及 4 条 InfrastructureTest。该汇总不能证明测试运行时采用了上述发布包。
- 本次复跑前端 17 个文件、118 条全部通过，Python 离线工具 13 条全部通过。另做了独立构建、JAR 类与内嵌依赖比对、Compose 离线渲染、虚拟时钟与核账反例检查。本机 Docker Linux 引擎不可用，未重跑 Java 外部依赖集成、真实栈冒烟和任何带压测试。
- **先修交接**。固定实际构建模块，重新核验部署包，先检查再复位，按版本建库，补齐服务账户和隔离脚本。用无业务数据的独立目录验证一次从零启动、三版本切换、错误卷拒绝和真实 MQ 冒烟。
- **再修验收工具**。让上述反例被拒绝，核清每窗即时调度、全部建单动作去向、同单支付分位数与必填统计。采样器使用 `--interval-ms 1000` 表示 1 秒，并指定覆盖整轮的 `--duration-seconds`，目前默认只有 5 秒。
- **最后交独立 QA**。完成 [G03 回执](v92-g02-qa-handoff.md#L181)后按[计划](v92-execution-plan.md#L140)做 H01–H06，按档核对有效配对、守恒、重试、锁等待、恢复积压和支付 P99。未拿到报告前保留“待外测”状态。
