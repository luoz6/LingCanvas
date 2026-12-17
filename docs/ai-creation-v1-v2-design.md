# LingCanvas · 灵绘 AI · V1–V2 核心技术详细设计

[返回改造总纲](./ai-creation-platform-plan.md) · 2026-12-14 · [本地启动及已实现的购买接口](./ai-v0-runbook.md)

当前已实现 V1a 的购买、模拟支付、算力到账和本地演示创作任务闭环，包括报价校验、算力冻结与结算、固定并发槽位和 MinIO 私有下载。万相 2.2 Flash 已完成接口适配及模拟联调，真实小额交付待验证。配置与限制见[试用说明](./ai-v0-runbook.md#可选的万相-22-flash-试用)。

V0 验证基础工程和消息收发。V1a 跑通普通购买、模拟支付、算力到账和私有图片下载。V1b 加固关单、故障接管和成本对账。V2 加入限时抢购，复用已有接口。V3 的公平调度和社区见总纲。以下为完整目标设计，实施时按第 7 节分批验收。

## 1. 前端和服务端共用的购买契约

| 操作 | 契约 | 成功与重试 |
| --- | --- | --- |
| 提交购买 | `POST /api/purchases`，请求头 `Idempotency-Key`，请求体含 `orderType`、`packageId` | `SECKILL` 还需填写 `campaignId`、`packageVersion` 和原报价 `campaignPriceFen`。受理事务提交后返回 202、`requestId` 与 `purchaseNo` |
| 查询购买 | `GET /api/purchases/{requestId}` | 以当前用户和原请求号查询。购买服务通过订单内部查询接口按 `purchaseNo` 汇总，不跨库联表 |
| 发起支付 | `POST /api/orders/{orderNo}/payments`，Gateway 路由至 Order | Order 校验归属、金额、待支付状态和截止时间，内部调用 Pay。重复发起返回原支付单或当前核对状态 |
| 查询模型报价 | `GET /api/models/{modelId}/quote`，Creation 提供 | 返回 `modelId`、`pricingVersion`、`costCredits`。Catalog 可缓存展示，提交时由 Creation 复核 |
| 创建任务 | `POST /api/tasks`，请求头 `Idempotency-Key`，请求体含 `modelId`、`pricingVersion`、提示词和参数 | 已受理的同参数重试直接返回原任务。新请求若报价过期，返回 409、`PRICE_CHANGED` 和最新报价，不冻结算力 |
| 查询或取消 | `GET /api/tasks/{taskId}`、`POST /api/tasks/{taskId}/cancel` | 只允许本人操作，排队中可取消。执行中返回当前状态，不提前解冻 |

购买和创作分别以 `(user_id, request_id)` 去重。用户身份取自登录态。对规范化业务参数计算摘要，同一请求号不同参数返回 409。首次提交响应丢失后复用原号，先查已受理记录，再做活动限流。购买发生并发插入冲突，或首次查询后遇到调价、下架时，先回滚再查询已提交记录。同参数请求已受理时沿用原购买号和快照，查无记录时保留原错误。未进入受理事务的限流返回 429，允许原号稍后重试。

查询响应包含 `requestId / purchaseNo / orderNo / orderStatus / fulfillmentStatus / expireAt / amountFen / credits`。订单尚未创建时 `orderNo` 和 `expireAt` 为空，页面显示“已受理，等待建单”。订单查询超时显示“状态查询中”，不能当作未建单。仅 `PENDING_PAYMENT` 且未到期时显示支付按钮。已支付但未收到到账回执时显示“算力发放中”。

## 2. 表结构与关键约束

每个服务使用独立 MySQL 事务数据源。下表列出核心字段，省略创建及更新时间。业务编号使用分布式 ID，对外按字符串传输。金额用整数分，供应商成本统一为同币种的整数微单位，算力为整数，所有时间统一用 UTC。外部请求号、渠道号保留原字符串。

### 2.1 商品与活动库

| 表 | 关键字段 | 约束与索引 |
| --- | --- | --- |
| `ai_application` | app_id、title、cover、description、status | 主键 app_id，Catalog 维护展示内容 |
| `application_model` | app_id、model_id、display_order | 主键 (app_id, model_id)，仅引用模型编号，不保存计费规则 |
| `credit_package` | package_id、version、price_fen、credits、status | 主键 package_id，校验价格与算力均为正 |
| `purchase_request` | purchase_no、user_id、request_id、payload_hash、order_type、package_id、snapshot、reservation_id | 主键 purchase_no，唯一 (user_id, request_id)。快照含套餐版本、实付分、发放点数和活动信息 |
| `campaign` | campaign_id、package_id、start_at、end_at、status、package_version、price_fen、total、available | 主键 campaign_id，0 ≤ available ≤ total |
| `campaign_user_quota` | campaign_id、user_id、reservation_id、status、version | 主键 (campaign_id, user_id)，每人每活动一行。只指向最近一次预占 |
| `campaign_reservation` | reservation_id、purchase_no、campaign_id、user_id、status、released_at | 主键 reservation_id，唯一 purchase_no，索引 (status, created_at, reservation_id)。保留每次历史 |

V1a 写入应用、套餐、购买请求和建单事件。创作任务在 Creation 库按用户和请求号幂等，报价、算力账本、调用尝试、并发槽位和私有资产也留在本库。V2 追加活动、资格、预占三张表。普通购买不占用活动名额，购买请求和订单的预占号使用 SQL `NULL`，快照中的活动号为空。

### 2.2 订单库与支付库

| 库与表 | 关键字段 | 约束与索引 |
| --- | --- | --- |
| Order · `orders` | order_no、purchase_no、user_id、order_type、reservation_id、snapshot、amount_fen、credits、status、fulfillment_status、expire_at、paid_at | 主键 order_no，唯一 purchase_no，唯一 reservation_id（允许空）。索引 (status, expire_at, order_no)、(fulfillment_status, paid_at, order_no) |
| Pay · `payment` | order_no、payment_no、channel、channel_trade_no、amount_fen、expire_at、status、next_check_at、closed_at、version | 主键 order_no，唯一 payment_no，唯一 (channel, channel_trade_no)。索引 (status, next_check_at, order_no) |
| Pay · `payment_exception` | exception_id、order_no、channel、channel_trade_no、reason、status、resolved_at | 主键 exception_id，按渠道交易号和异常原因去重，保留迟到扣款处理记录 |

一笔订单最多对应一条支付记录。普通订单的 `orders.reservation_id`、未分配的 `payment_no`、`channel` 和 `channel_trade_no` 必须使用 SQL `NULL`，不能用空字符串或 0 占位。未发起支付即关单时，用关闭请求携带的订单号、金额和截止时间写入关闭记录，不虚构支付编号。进入 `PAYING` 前必须已有支付编号与渠道，渠道交易号待确认后填写。

终止未建单请求时，订单服务可用原购买快照插入状态为 `CLOSED` 的订单，和正常建单竞争同一个 purchase_no，避免另建互不约束的关闭表。

### 2.3 创作库

| 表 | 关键字段 | 约束与索引 |
| --- | --- | --- |
| `ai_model` | model_id、name、status、current_pricing_version | 主键 model_id，指向当前报价 |
| `ai_model_pricing` | model_id、pricing_version、cost_credits、effective_at | 主键 (model_id, pricing_version)，发布新版本，历史版本不可覆盖 |
| `ai_provider` | provider_id、name、status、concurrency_limit、safety_window_ms | 主键 provider_id，限制可领取槽位数，记录渠道认可的安全等待时长 |
| `ai_model_route` | model_id、provider_id、upstream_model、priority、status | 主键 (model_id, provider_id)，按可用状态和优先级选路 |
| `credit_account` | user_id、available、frozen、granted、consumed | 主键 user_id，各余额非负 |
| `credit_ledger` | ledger_id、user_id、biz_type、biz_id、action、delta_available、delta_frozen、delta_consumed | 唯一 (biz_type, biz_id, action)，索引 (user_id, created_at, ledger_id) |
| `creation_task` | task_id、user_id、request_id、payload_hash、model_id、pricing_version、params、cost_credits、status、current_attempt_id、next_run_at、worker_id、lease_version、lease_until、heartbeat_at | 主键 task_id，唯一 (user_id, request_id)，索引 (status, next_run_at, task_id)、(status, lease_until, task_id) |
| `task_delivery` | attempt_id、png、digest、verified、failures | 本地演示渠道的临时交付数据，按调用尝试唯一，终态事务中删除 |
| `task_attempt` | attempt_id、task_id、attempt_no、provider_id、upstream_task_id、status、next_check_at、check_round | 主键 attempt_id，唯一 (task_id, attempt_no)，唯一 (provider_id, upstream_task_id)，索引 (status, next_check_at, attempt_id) |
| `provider_slot` | provider_id、slot_no、task_id、attempt_id、status、occupied_at、isolated_until、version | 主键 (provider_id, slot_no)，唯一 attempt_id，索引 (status, isolated_until, provider_id, slot_no)。空闲时绑定字段为 NULL |
| `budget_daily` | scope_type、scope_id、biz_day、limit_value、reserved_value、used_value | 主键 (scope_type, scope_id, biz_day)，用户按次数，渠道和平台按成本 |
| `model_cost_ledger` | attempt_id、provider_id、budget_day、estimated_cost、actual_cost、status、provider_bill_id | 主键 attempt_id，按渠道账单明细核对，未知成本保留空值 |
| `asset` | asset_id、task_id、attempt_id、owner_id、image_index、object_key、digest、visibility、audit_status | 唯一 (task_id, image_index)，唯一 object_key，索引 (owner_id, created_at, asset_id) |

**报价与路由。** Catalog 管套餐售价与发放点数，Creation 管模型单次消耗、路由与并发。V1a 按模型每次固定点数。发布价格时在同一事务新增定价版本并切换当前版本。提交任务先查幂等记录，再在冻结事务内校验当前版本、读取服务端价格，将 `model_id + pricing_version + cost_credits` 固定到任务。若价格变化，用户重新确认后以新请求号提交。重试、改换等价渠道、结算均沿用任务快照，实际渠道记在调用尝试中。降低并发上限时暂停领取超出上限的槽位，已运行任务自然结束。

本地 V1a 用 `ai-task-ready` 唤醒调度器。并发上限为零时停止新受理。领取时锁定渠道配置及全部槽位，先统计已占用和隔离槽位，再从上限内选择空位。即使路由已下架，独立扫描仍会释放超时排队任务的冻结算力。

本地演示生成器使用 90 秒租约，接管时递增版本，更新时校验执行者、版本、尝试号、状态和有效期。生成完成后在同一事务中暂存图片与摘要，释放槽位并转入 `DELIVERING`。上传前先核对原对象，只有缺失时才执行条件写入。交付失败最多重试 4 次。回读校验通过后先记录验证结果，再将作品、消费流水和成功状态同事务提交。结算异常保留已校验记录供恢复。付费上游的调用核对与槽位隔离按 V1b 实施。

### 2.4 各服务自有事件表

| 表 | 关键字段 | 约束与索引 |
| --- | --- | --- |
| `outbox_event` | event_id、topic、biz_id、payload、deliver_at、state、next_send_at、owner、lease_version、lease_until、attempts、last_error | 主键 event_id，索引 (state, next_send_at, event_id)、(state, lease_until, event_id) |
| `consumed_event` | consumer_group、event_id、processed_at | 主键 (consumer_group, event_id)，与业务更新同事务提交 |

## 3. 购买、支付、关单与重购

### 3.1 抢购受理事务

活动维度的 Lua 令牌桶按时间补充令牌并限制突发容量。速率从 MySQL 可持续预占吞吐测得，多实例共享同一个活动桶。令牌用完返回繁忙，无须在取消订单时归还令牌。Redis 不可用时暂停新抢购，已受理请求仍可查，后台继续处理付款与释放。

1. 校验请求归属、套餐和价格版本。抢购额外校验活动并生成预占号。记录购买请求快照。普通购买直接进入第 4 步。
2. 首购创建资格行。重购仅当旧行是 `RELEASED` 时更新为 `RESERVED` 并换成新预占号。已占用或已购买拒绝新请求。
3. 使用数据库时间条件更新活动行，要求状态开放、开始时间 ≤ 当前时间 < 结束时间、套餐版本匹配且库存大于零。减一成功后插入 `RESERVED` 预占记录。
4. 同事务写 `ai-order-create`，全部成功才提交。任一业务条件不满足整体回滚。服务端定价发生变化时要求用户重新确认。

### 3.2 订单状态机

| 原状态 | 触发与条件 | 新状态和同事务副作用 |
| --- | --- | --- |
| 无 | 普通或抢购建单，购买编号未使用 | `PENDING_PAYMENT`，固定 expire_at，V1b 起写到期事件 |
| 无 | 对超期未建单请求执行终止，先取得唯一购买编号 | `CLOSED`，写关闭事件。晚到的创建事件读到关闭记录后结束 |
| `PENDING_PAYMENT` | 到期或用户取消 | `CLOSING`，禁止新支付，写支付关闭请求 |
| `PENDING_PAYMENT / CLOSING` | 支付服务确认实付且金额一致 | `PAID`，履约置 `PENDING`，写已付事件 |
| `CLOSING` | 支付服务确认渠道未付且不可再扣款 | `CLOSED`，写关闭事件 |
| `PAID` | 创作服务确认算力到账 | 保持 `PAID`，履约置 `GRANTED` |
| `CLOSED` | 收到真实扣款凭据 | 保持关闭，登记异常并走退款或人工核对，禁止发放 |

终止请求与建单并发时，若建单已先成功，终止方读取已有订单并按正常关闭流程处理。活动服务仅收到最终关闭结果才释放预占。查询超时或找不到订单均不能直接释放。

### 3.3 支付入口与渠道状态机

1. Gateway 把发起支付请求交给 Order。Order 从登录态取用户身份，核对订单归属、待支付状态、截止时间和快照金额。客户端不指定实付金额。Order 在数据库事务外通过 OpenFeign 调用 Pay，传 `orderNo / amountFen / expireAt`。
2. Pay 按订单号创建或读取支付记录。已经关闭、正在关闭或已过期时禁止新提交。重复请求的金额或截止时间不一致时拒绝并记录异常。内部调用超时后按原订单号查询或重试，不能换号再扣款。
   V1a 模拟支付中，待支付订单过期后由 Order 向 Pay 查询原支付。Pay 在事务内使用 `FOR SHARE` 等待并发写入完成，查询超时设为 2 秒。已支付返回原结果，超时返回 503，避免将尚未提交的成功支付判为未付款。
3. Pay 先用条件更新取得提交权并提交事务，再在事务外按同一支付编号调用渠道。外部回调直接由 Pay 的渠道入口处理，校验凭据、交易号和金额。支付状态更新与结果事件同事务提交。

V1b-1 已实现模拟支付到期关闭与异常恢复。Order 使用定时事件和扫描两条路径，只有先锁定订单并成功转为 CLOSING 的事务写首个关闭请求。支付与关闭按同一支付表主键串行执行。模拟渠道只以本地事务结果为准，已支付则补发原支付凭证。缺少可信终态时按递增间隔补查 6 次，最后一次等待到期后保留 CLOSING 并转人工核对。真实渠道查单与退款仍属后续工作。

Order 保存支付编号和渠道交易号。终态冲突由 Order 在消费事务内写入本库 `order_exception`，按订单、原因和凭证摘要去重，保留原终态。Pay 的 `payment_exception` 负责渠道侧证据。Order 使用 `ix_recheck(status,next_check_at,order_no)` 分别扫描关闭核对和履约核对。已付待履约满 5 分钟后，先在事务外查询 Creation 发放流水，再锁定订单复查状态。匹配流水直接确认履约，明确缺失时才允许有限重投已核验的原事件。详见[恢复与核对说明](./ai-v0-runbook.md#v1b-1-到期关单与支付核对)。

| Pay 当前状态 | 触发条件 | 处理结果 |
| --- | --- | --- |
| 无记录 | 有效发起请求 | 插入 `INIT`，分配支付编号，尚未调用渠道 |
| 无记录 / `INIT` | 关单先取得写入权 | 写 `CLOSED` 和关闭事件。若并发插入冲突，重新读取现有状态后处理 |
| `INIT` | 未到截止时间，按版本成功取得提交权 | 提交 `PAYING` 后才允许访问渠道。未取得提交权的线程不得发送 |
| `PAYING` | 请求超时或连接中断 | 转 `UNKNOWN`，按原支付编号核对，不推断失败 |
| `PAYING / UNKNOWN` | 收到关闭请求 | 转 `CLOSING`，持久化关闭意图，先查单再尝试关闭。未确定结果时保留关闭意图 |
| `PAYING / UNKNOWN / CLOSING` | 渠道确认已付且金额一致 | 转 `PAID`，写支付成功事件。迟到的提交响应不得覆盖已付状态 |
| `CLOSING` | 渠道确认交易关闭且不能再次扣款 | 转 `CLOSED`，写关闭事件 |
| `PAID / CLOSED` | 重复或相互矛盾的结果 | 相同结果直接确认，矛盾结果记录异常并核对，不自动改变终态 |

**竞态示例。** Pay 已提交 `PAYING`，调用渠道前线程暂停，关单请求此时到达。渠道暂时查无此单，无法排除原请求稍后提交。须保留 `CLOSING`，直到渠道按同一支付编号阻止后续扣款，或确认渠道受理窗口已结束且没有扣款。渠道不支持可靠判定时转人工核对。慢线程恢复后要复查状态，不能凭旧版本再次发起支付。

### 3.4 重购时如何挡住旧消息

活动服务对已付和已关闭事件使用相同的加锁顺序。先按活动和用户锁定资格行，再核对预占号和流水状态。仅 `RESERVED` 可变为 `SOLD` 或 `RELEASED`。释放必须满足以下条件。

```sql
UPDATE campaign_user_quota
SET status = 'RELEASED', version = version + 1
WHERE campaign_id = ? AND user_id = ?
  AND reservation_id = ? AND status = 'RESERVED';
```

同事务将对应预占流水从 `RESERVED` 更新为 `RELEASED`，库存加一并写消费记录。任一预期变更未命中则回滚，重新核对。原预占已经释放的重放可安全确认，相互冲突的结果进入对账。支付确认按同样约束锁定资格并转为 `SOLD`，无需再次扣库存。

**验证例**　R1 超时释放后，用户以新请求创建 R2。再投递 R1 的关闭消息，即使事件号变化，R2 仍为 `RESERVED`，可售数不变，原请求仍可查到 R1 的关闭结果。

## 4. RocketMQ 消息契约与恢复

选用 [RocketMQ Java gRPC SDK](https://rocketmq.apache.org/zh/docs/sdk/01overview/)，客户端连接 Proxy。部署时固定服务端和客户端版本，验证 Java 17、Spring Boot 3.3 下的启动、收发、定时投递和重试。普通和[定时消息](https://rocketmq.apache.org/zh/docs/featureBehavior/02delaymessage/)独立建 Topic，按环境加前缀。

统一信封含 `eventId`、`schemaVersion`、`bizId`、`occurredAt`、`traceId` 和 `payload`。同一事件重投保留 eventId。业务编号用作消息 Key，消费端仍需检查数据库唯一约束与状态。消息不传模型密钥、图片内容或完整提示词。

| Topic | 类型 | 生产方 → 消费组 | 关键载荷及处理 |
| --- | --- | --- | --- |
| `ai-order-create` | 普通 | Campaign → order-create | purchaseNo、userId、orderType、snapshot、reservationId。按购买编号建单 |
| `ai-order-terminate` | 普通 | Campaign → order-terminate | 复用原抢购快照及 createBy。超出建单截止时间后按原购买编号登记关闭 |
| `ai-order-expire` | 定时 | Order → order-expire | orderNo、expireAt。按订单实际截止时间检查 |
| `ai-payment-close-requested` | 普通 | Order → pay-close | orderNo、amountFen、expireAt。先记录关闭意图，再决定是否查渠道 |
| `ai-payment-closed` | 普通 | Pay → order-close | orderNo、amountFen、expireAt、closedAt、可空 paymentNo。按订单号、金额和截止时间匹配，仅允许关闭 CLOSING 订单 |
| `ai-payment-confirmed` | 普通 | Pay → order-payment | orderNo、paymentNo、channelTradeNo、amountFen。核对后转已付 |
| `ai-order-paid` | 普通 | Order → campaign-sold、creation-grant | orderNo、userId、reservationId、credits。两个消费组分别确认预占和发放算力。普通订单跳过预占操作 |
| `ai-order-closed` | 普通 | Order → campaign-release | orderNo、purchaseNo、reservationId。仅活动订单释放原预占 |
| `ai-credit-granted` | 普通 | Creation → order-fulfillment | orderNo、ledgerId、credits。履约改为已到账 |
| `ai-task-ready` | 普通 | Creation → task-dispatch | taskId。唤醒调度器，实际领取依据数据库状态 |
| `ai-task-check` | 定时 | Creation → task-check | taskId、attemptId、checkRound。核对当前调用，忽略过期轮次 |
| `ai-api-access` | 普通，可选 | Gateway → api-stats | 匿名访问事件号、接口、耗时。允许降级，独立于关键事务 |

### 4.1 事务提交、唤醒与多实例投递

V0 验证基础收发。V1a 使用单实例投递器，成功提交事务后用 `afterCommit` 异步唤醒本地扫描，多个通知可合并。唤醒只传递信号，不在请求线程发送消息。唤醒失败不能把已提交的请求改为失败，周期扫描负责恢复。V1b-2 支持多实例竞争领取和过期租约回收。

每次按 READ COMMITTED 隔离级别领取最多 8 条。先按 `ix_lease` 取最多 4 条过期租约，剩余名额按 `ix_ready` 取待发事件。分开查询避免跨索引排序扩大锁范围。每次领取递增租约版本，租期为 60 秒。发送前和写回结果时先取得行锁，再用下一条语句的数据库时间校验有效期，避免锁等待消耗租约后仍沿用等待前的时间。续租成功才计一次尝试，事务提交后才发送。迟到的确认和失败都不能改写过期租约或新持有者的结果。

过期回收时若累计已尝试 10 次，记录结果未知并转 FAILED，禁止继续自动接管。已有的业务补偿和经审计的人工补投可以显式转回 PENDING，保留累计次数。正常停机时仅释放执行者、版本和发送前尝试次数仍匹配的有效租约。在途事件由原执行者完成，若中断则按过期规则核对。

本地 Compose 使用 `outbox_replay` 记录人工恢复。在同一事务中核对原事件及消费记录、登记审计、唤醒原行。已发送事件还须核对对应消费组的 RocketMQ 死信及消息体摘要。补投保留原事件号、载荷、定时目标、累计尝试次数。消费和补投发生竞态时由消费组去重及业务唯一约束保证幂等。

建议将发送适配和消息格式封装到 `lingcanvas-rocketmq-framework`，将事件表写入、唤醒、领取、重试封装到 `lingcanvas-outbox-framework`。通用投递器不引用订单或 AI 业务服务。

1. 业务事务插入 `PENDING` 事件。普通消息可立即发送，定时消息的 `deliver_at` 表示业务触发时刻，`next_send_at` 表示投递器何时可以发送，二者分开。
2. 投递器通过短事务用 `FOR UPDATE SKIP LOCKED` 分批领取到期可发送的行，置 `SENDING`，填入执行者、租约截止时间并递增版本，提交后再发送。
3. 收到 Broker 确认后按事件号、执行者、租约版本和 `SENDING` 条件更新为 `SENT`。失败退避重试，超限置 `FAILED` 并告警。租约过期重新领取，允许重复发送。人工补投沿用原事件号并记录原因。
4. 已过期的定时事件仍发往原 Delay Topic，保留原 `deliver_at` 时间戳，由消费者处理。禁止省去时间戳改发普通消息。若选定 SDK 不接受过去时间，适配层改用其允许的最近未来时刻，消息体中的 `expireAt` 保持不变。验收时验证过期与未来两种投递。
5. 订单消费者以数据库中的截止时间判断是否关单。提前收到时保留原截止时间，重复收到时按状态幂等处理。到期 10 秒后扫描器按状态、截止时间和主键分页补查，复用相同的业务入口。投递器只根据 Broker 确认更新发送结果。

### 4.2 消费与对账

V1a 的四个购买主题在登记消费记录前校验信封。`schemaVersion` 必须是 JSON 整数 1，`eventId` 使用标准小写 UUID，`traceId` 非空、无首尾空白且不超过 128 个字符。`bizId` 是正整数的十进制字符串，建单时与 `purchaseNo` 一致，支付确认、已付和到账时与 `orderNo` 一致。重复 JSON 字段或多余的尾部内容会导致消费失败。

消费者在本地事务内登记消费组与事件号，执行业务状态迁移，必要时插入下一事件。提交后确认消费。已提交的同组同事件直接确认。不同事件号重复描述同一业务时，由订单、预占、流水上的约束挡住重复副作用。

数据库悲观锁冲突时，消费者随机等待 15 至 60 毫秒，重新从登记消费记录开始执行，含首次最多 3 次。其他错误直接返回消费失败，交由 RocketMQ 按消费组配置处理。

临时异常回滚并按 [RocketMQ 消费重试策略](https://rocketmq.apache.org/zh/docs/featureBehavior/10consumerretrypolicy/) 处理。死信按业务号核对后再重放。需要查渠道、下载图片或执行模型时，先落可恢复的待处理状态，交给执行器完成外部 I/O。

- 已受理但长期无订单，按 purchaseNo 查单和补投，超出受理期限走第 3 节终止流程。
- 自受理 15 秒起核对。两分钟建单期限内，明确查无订单时最多补投三次原建单事件。预占仅在通过订单内部查询核验购买号、预占号、金额和算力后绑定订单号。终态消息先到且未绑定时触发核对，后续结果必须匹配绑定订单号。
- 已付未到账，按 orderNo 查创作流水。缺流水补投已付事件，已有流水补发到账回执，严禁直接再次加余额。
- 到期未关闭或长期关闭中，按 orderNo 查本地支付状态。已提交渠道的交易按原 paymentNo 核对，禁止仅凭本地超时归还库存。

## 5. 算力账本与平台成本

### 5.1 用户账本

| 动作 | 业务唯一依据 | 可用变化 | 冻结变化 | 消费变化 |
| --- | --- | ---: | ---: | ---: |
| GRANT | 订单号 | +N | 0 | 0 |
| FREEZE | 任务号 | −N | +N | 0 |
| CONSUME | 任务号 | 0 | −N | +N |
| RELEASE | 任务号 | +N | −N | 0 |

**首次到账。** 在同一事务内按用户主键幂等创建全零账户，已有账户时不修改余额。同一用户的发放通过账户行串行处理。直接插入订单的 GRANT 流水，避免先锁定不存在的流水导致不同用户插入时发生间隙锁冲突。只有新增成功才增加可用额与累计发放量，并写入到账回执。唯一键冲突时锁定原流水，核对用户和点数，复用原流水号修复回执，不再次加款。同一用户两笔不同订单并发首次到账，应只建一行账户并累计两笔金额。

提交任务时仅允许可用余额 ≥ N 的条件更新，冻结、流水、任务、就绪事件同事务提交。余额不足全部回滚。消费和释放是两个不同动作，单靠流水唯一索引无法互斥。两者必须先抢占同一任务的合法终态，再更新账户和流水，任一步失败回滚。

每天按用户核对 **累计到账 = 可用 + 冻结 + 累计消费**，再将冻结余额与所有未结算任务的冻结量求和比对。活动侧按同一时间截面核对 **总库存 = 可售 + 有效预占 + 已售**。发现差异先定位明细，禁止按快照直接覆盖余额。

### 5.2 平台成本

V1a 的真实模型试用限制并发、累计受理数和累计预估费用。V1b-4 增加平台、渠道和用户三级日预算，保留原试用累计限制。本地演示渠道无外部费用，不占用三级预算。万相 402 每次预估 140000 微元，平台和渠道按微元记账，用户按调用次数记账。

`wan_submission` 记录工作空间、一次性授权、查单用量、短期结果地址和异常原因。`wan_receipt` 独立保存受理或拒绝回执，状态写入回滚后按原尝试重放。迟到回执可以恢复尚未绑定上游编号的待核对任务。人工恢复查单、关闭和确认账单写入 `wan_review`，详见[人工核对步骤](./ai-v0-runbook.md#万相人工核对)。

领取时按平台、渠道、用户的顺序锁定预算行，将预算预留、成本记录、尝试与槽位领取一并提交。预算不足时只推迟 `next_run_at`，不占槽位、不写尝试，原用户冻结保留到取消或排队超时。授权发送前再次核对预算，避免已确认账单超出预估后仍放行。跨北京时间零点时先核对新日预算，再迁移预留。无法授权时，原尝试记录为 `NOT_SENT` 后释放预算与槽位，任务重新排队。

明确未发送时释放全部预留。其余结果保留预留直到账单确认，`BILL` 按原预算日扣减预估并结转实际金额，同时把用户预留转为一次已用调用，即使实际费用为零。算力退款独立于平台成本。实际金额超出日预算时按实入账并记录告警，当天拒绝新的调用授权。历史账本由 [10-creation-budget.sql](../sql/ai/10-creation-budget.sql) 回填，核对口径见[运维手册](./ai-v0-runbook.md#v1b-4-日预算与成本对账)。

## 6. 任务执行、接管与交付

### 6.1 调度与状态迁移

就绪通知、释放槽位后的主动唤醒、短周期扫描都调用同一个调度入口。没有空闲槽位时允许确认就绪消息，任务仍留在数据库中。V1a 按等待时间选择，使用固定槽位。V1b 启用自动接管、槽位隔离和预算预留，V3 再引入用户权重与渠道自适应并发。

| 当前状态 | 触发与下一步 |
| --- | --- |
| `QUEUED` | 领取到期任务和空闲槽位，写调用尝试，V1b 同时预留预算并建立租约，进入 `SUBMITTING`。用户在领取前取消则转 `CANCELLED` 并释放冻结 |
| `SUBMITTING` | 明确受理转 `RUNNING`，同步返回结果转 `DELIVERING`。明确未受理且可重试则释放槽位并回到 `QUEUED`，保留用户冻结与原排队时间 |
| `SUBMITTING / RUNNING` | 结果不明转 `UNKNOWN`，按原尝试核对。明确失败且不再重试则转 `FAILED` 并解冻 |
| `UNKNOWN` | 确认上游仍执行则恢复 `RUNNING`，已有结果转 `DELIVERING`。超过核对期限按约定结束并返还额度，成本单独追踪 |
| `RUNNING` | 模型完成转 `DELIVERING`，释放该尝试占用的渠道槽位并唤醒调度器 |
| `DELIVERING` | 上传并校验完成后转 `SUCCEEDED` 并消费冻结。下载暂时失败只重试交付，最终不可交付则转 `FAILED` 并释放 |
| `SUCCEEDED / FAILED / CANCELLED` | 保持终态，迟到回调只做核对，不能重新结算或再收费 |

### 6.2 租约与重复调用（V1b）

- 领取使用短事务和行锁，递增 `lease_version`。执行者定期按 worker_id、版本和当前尝试续约。所有执行结果写入要求当前尝试及租约仍有效。回调先保存核对信息，再由持有效执行权的处理器统一结算。
- 接管方更新租约版本，先按上游任务号或原幂等键查询。请求已发出但响应丢失时，若渠道无法按幂等键查询且不能保证重复提交安全，维持待核对，不新建调用尝试。只有明确未受理才允许重新提交。
- 执行租约和渠道槽位分别维护。进程失联时上游可能仍在执行。任务接管不会自动释放原槽位，按第 6.3 节独立核对。
- 请求体写入前的本地授权失败记录为 `NOT_SENT`，释放该次尝试的槽位及三级预算。已发送或发送结果不明时保留原尝试继续核对。
- 万相提交明确返回 429 时按 `Retry-After` 等待，缺省 10 秒，最多重试两次且沿用原排队截止时间。保存拒绝回执后，当前尝试释放槽位，渠道和平台成本结为零，用户当日计一次已调用。`QUEUED` 期间保留冻结，允许下一次领取重新校验三级预算。每次安排重试均占用一个试用名额，无法在时限内重试或用尽试用额度时按失败释放冻结。

### 6.3 渠道槽位的隔离与回收

| 状态 | 进入条件 | 允许的下一步 |
| --- | --- | --- |
| `FREE` | 没有绑定任务，时间字段为空 | 按槽位版本领取，写 task_id、attempt_id、occupied_at，转 `OCCUPIED` |
| `OCCUPIED` | 已分配给单次调用 | 已完成或明确未受理时释放。执行者失联或受理结果不明时转 `ISOLATED`，写入首次复查时间 |
| `ISOLATED` | 保留原尝试绑定，禁止调度新调用 | 已确认仍在执行且已恢复监控时回到 `OCCUPIED`。确认结束或达到可证明的渠道安全期限后释放。其余情况延后复查并告警 |

V1b-3 使用原有的 `heartbeat_at`、`lease_version`、`isolated_until` 和槽位版本。执行者每 25 秒为当前正在处理的任务续期至 90 秒，单次领取最多续期 5 分钟。先取得任务锁，再读取数据库时钟，旧版本或过期租约不能续期。任务主动交回等待下一轮查询时清空执行者，避免把正常轮询当成失联。

接管时轮换扫描 DELIVERING、RUNNING 和 SUBMITTING，每次限定单个状态，按 `ix_lease` 的租约时间和任务号顺序领取一条，跳过已锁任务。SUBMITTING 仅允许本地模型接管。执行者在结算最后一步用数据库时间再次校验持有者、租约版本和有效期。等待账户等行锁导致租约失效时，资产、点数流水、交付清理和槽位变更一起回滚，下一位执行者可沿用已验证内容。

已授权的万相提交结果不明确时，保留原尝试并转 UNKNOWN，槽位转 ISOLATED。接管已失联的 RUNNING 执行者时先隔离，使用原任务号和原工作空间查单。确认仍在执行时恢复 OCCUPIED。旧版本遗留的 UNKNOWN 占用槽位由回执核对任务自动转入隔离。

隔离扫描器每 15 秒按 `ix_isolation` 取最多 16 个到期槽位，在短事务里递增槽位版本并安排下次检查，在事务外查单。写回时再次锁定任务，核对原任务状态、租约版本、上游编号和槽位绑定。结果可用时只交接下载和交付。没有可靠任务号或工作空间时保留隔离，等待补录凭证。扫描使用 MySQL，不依赖额外的延时消息。

授权后受理结果仍不明确的任务默认满 24 小时退款。回执核对、隔离查单前后（含查单异常）及人工恢复在锁定任务和槽位后按原授权时间判断。超期时先将任务转 FAILED，返还冻结，保留待核对成本与原槽位。即使存在待应用回执也要先退款。人工恢复在退款事务提交后返回冲突。

退款后仅核对渠道是否结束。迟到受理凭证可补齐原上游编号，明确拒绝、查单确认结束或人工核实后才能释放。迟到成功不会下载、入库或再次结算。隔离时间只是复查时间，不能证明渠道已经停止执行。只有任务进入终态且原尝试不再绑定槽位才可确认账单。历史隔离记录若已提前确认账单，迟到的渠道终态保留为核查证据，标记 LATE_CONFLICT，不改写原账单。

回收时同时匹配渠道、槽位号、原 attempt_id 和 version，条件更新为 `FREE`，清空原绑定和时间字段并递增版本。提交后唤醒调度器。旧回调或过期扫描结果不得释放已经复用的槽位。

### 6.4 私有交付和清理

对象路径用 `ai-assets/{userId}/{taskId}/{attemptId}/image-{index}.webp`，扩展名与实际格式一致。同一次尝试按序号和摘要复用已上传对象，摘要冲突转核对。不同尝试隔离，避免旧节点覆盖已交付结果。

先保存私有文件并校验格式、数量和摘要，再提交作品元数据、终态及消费流水。上传后事务失败时按原路径恢复。清理程序只删除超过保留期、数据库无引用且没有进行中或待核对任务的对象，删除前再次确认。默认 `visibility=PRIVATE`。V3 增加审核流程，只有 `audit_status=APPROVED` 且作者已公开才对外展示。

## 7. 按版本验证

先在 V0 验证部署和收发。V1a 接入普通建单、支付确认、订单已付、到账回执和任务就绪事件。V1b-1 已增加订单到期、支付关闭请求、支付已关闭和订单已关闭事件。任务核对事件后续接入。V2 增加活动确认与释放消费组。网关统计按需启用。以下为各阶段验收目标，当前购买测试覆盖范围见 [Test-Trade.ps1](../scripts/ai/Test-Trade.ps1)。

| 版本 | 故障或操作 | 预期断言 |
| --- | --- | --- |
| V0 | 本地启动 Gateway、登录依赖和普通数据源，使用 RocketMQ 收发测试事件 | 登录成功，AI 新服务不走旧分片配置，未启动 Kafka 或 Redis 队列仍能收发 |
| V1a | 新用户普通购买、模拟支付、到账、出图、私有下载 | 本人可下载，其他用户不能访问。模拟渠道明确失败时返还冻结，真实渠道完成一次小额交付 |
| V1a | 购买提交后丢失响应，使用同一请求号重试，随后修改参数再试 | 同参数只有一单，异参数返回 409 |
| V1a | 禁用一次提交后唤醒，再恢复唤醒并记录建单时间 | 扫描能补投且不重复建单。分别记录两组受理到建单的 P50、P99 |
| V1a | 同一新用户两笔不同订单并发到账，分别重放 | 一行账户、两笔 GRANT，余额为两笔发放量之和 |
| V1a | 展示报价后调价，重新确认并提交，受理后再次调价 | 旧报价首次提交不冻结，已受理任务重试按原快照结算 |
| V1a | 10 点算力并发提交 100 个各需 1 点的不同任务，执行暂时挂起 | 最多冻结 10 点，余额非负，冻结总量等于待结算量 |
| V1a | 所有槽位占满后最后一个新任务通知已确认，不再提交任务 | 槽位释放后积压继续执行。关闭主动唤醒时扫描仍可恢复 |
| V1b | 关闭投递器后完成支付，再启动两个投递实例，模拟发出消息后进程退出 | 租约可回收，重放 100 次只入账一次，订单最终显示已到账 |
| V1b | 两笔从未发起支付的订单先关单，再收到迟到支付请求 | 两条关闭记录都能保存，空支付编号不冲突，渠道调用次数为零 |
| V1b | 支付已进入 PAYING，发起线程暂停，关闭时渠道暂查无单 | 保持核对，不能直接关闭或放行迟到提交 |
| V1b | 支付回调与超时关闭同时到达，渠道查询先超时后确认已付 | 未知期间不释放，最终仅一次发放 |
| V1b | 投递器暂停超过付款窗口后恢复，随后重复投递 | 消费者仍按原截止时间处理，仅产生一次有效关单，不重设支付窗口 |
| V1b | 节点暂停导致租约超时，旧节点恢复，回调与轮询同时返回 | 不盲目二次调用，过期执行者无法写终态，不重复扣费 |
| V1b | 隔离截止时渠道仍运行，之后确认结束并重新分配槽位，再收到旧回调 | 首次复查不放行，旧回调无法释放新调用的槽位 |
| V1b | 上传成功后数据库提交失败，或模型已计费但图片最终交付失败 | 前者复用对象，后者返还用户算力并保留平台成本 |
| V2 | 1000 份库存、10000 个不同用户竞争，分别调整令牌速率 | 库存不为负。分开统计繁忙、售罄和受理，记录锁等待、受理 P99、建单延迟 |
| V2 | R1 关单释放，R2 重购，重复原关闭消息并更换事件号 | R2 的资格和库存保持不变，R1 不再回补 |
| V2 | 先终止预占后收到迟到建单事件，或建单先成功后收到终止请求 | 前者不能创建可支付订单，后者按正常关单流程确认后才释放 |
| V2 | 消息中间件仅启动 RocketMQ，保留 Redis 缓存和限流，重启所有业务实例 | 无 Kafka 和 Redis 队列依赖，待投递、待核对和到期任务可以恢复 |
