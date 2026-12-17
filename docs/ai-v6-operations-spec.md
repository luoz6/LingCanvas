# V6 · 运营后台、渠道路由与交易对账

[规格总纲](ai-expansion-spec.md) · 依赖 [V5](ai-v5-community-spec.md) · 下一版 [演示与上线](ai-v7-showcase-spec.md) · 拟开发

**发布目标**　运营能审核并解释用户遇到的问题，创作者能跨设备查单。系统在权限、预算和模型能力约束内选择执行渠道，能说明每次决策。先上线只读查询和人工审核，再灰度路由。当前真实渠道仅覆盖万相试用，多渠道实验采用隔离适配器。

## 1. 角色与页面

| 路由 | 最小权限 | 操作 |
| --- | --- | --- |
| `/credits/orders` | 本人 | 分页列出正常单和抢购单，查看履约状态，跳转原购买进度 |
| `/ops` | VIEWER | 今日受理、交付、失败、队列长度、等待 P95、冻结点数、已确认成本和待核对成本 |
| `/ops/reviews` | REVIEWER | 看待审图片或帖子修订、批准、填写驳回理由、下架、解除封禁 |
| `/ops/tasks` | VIEWER | 按批次或任务定位每次尝试、渠道、状态、时点与结算。默认隐藏图片和提示词 |
| `/ops/channels` | VIEWER 读、OPERATOR 写 | 渠道健康、预算、占用和隔离槽位、当前窗口；暂停新领取、调并发上限和发布新报价 |
| `/ops/reconciliation` | FINANCE | 筛选差异、查看证据、发起重新核对、登记处理原因 |
| `/ops/audit` | AUDITOR | 查询操作者、动作、理由、目标版本、结果和关联 traceId。只读 |

角色独立授予，不隐含写权限。`GET /api/ops/me` 返回本人可用权限和有效期，未授权账号 403。服务端逐请求校验有效角色，前端仅按权限渲染菜单。首轮由部署人员在受控环境绑定账号，无公网授权接口。管理请求沿用用户鉴权，网关仅放行列举的路径，Creation 再查角色。原内部审核密钥保留服务内使用，浏览器永远不持有。公开演示入口读取 V7 静态案例。

## 2. 接口与字段

除个人订单外，路径前缀为 `/api/ops`。列表使用总纲游标，时间段为左闭右开，默认当天，最大 31 天。管理写操作传 `version,reason`，必填理由 2–200 字，携带幂等头。每次成功写入返回新版本，幂等重放返回首次结果。审计和状态修改同事务保存。越权、版本冲突与验证失败另记脱敏失败日志。

| 方法与路径 | 参数及响应 |
| --- | --- |
| `GET /api/purchases` | 本人 cursor、limit，返回 requestId、purchaseNo、orderNo、orderType、packageId、amountFen、credits、orderStatus、fulfillmentStatus、createdAt、expireAt。按申请时间及 purchaseNo 倒序 |
| `GET /overview` | from、to、providerId 可选。返回 `{asOf,timezone,accepted,succeeded,failed,queued,waitP95Ms,frozenCredits,confirmedCostMicros,reservedCostMicros,unavailableMetrics}` |
| `GET /reviews`、`GET /reviews/{kind}/{id}` | kind=ASSET/POST，按提交时间、ID 升序。详情含当前版本、受限预览、拟公开文字、审核历史。图片经 `GET /reviews/{kind}/{id}/image` 重新校验权限并禁止缓存 |
| `POST /reviews/{kind}/{id}/decision` | action=APPROVE/REJECT/BLOCK/UNBLOCK、publicReason、reason、version。返回 status 与 version。驳回和下架必填公开理由 |
| `GET /tasks`、`GET /tasks/{id}` | 状态、batchId、taskId、providerId 和时间过滤。详情含 attempts、decision、publicFailureCode、ledgerActions、deliveryStatus，按时间升序 |
| `GET /channels` | 每项含 providerId、status、version、hardLimit、currentLimit、occupied、isolated、breaker、cooldownUntil、remainingBudgetMicros、lastSampleAt |
| `PUT /channels/{id}` | version、reason、enabled、hardLimit。范围 1 至已配置物理槽位数。禁用只阻止新任务，存量继续核对 |
| `POST /models/{id}/prices` | version 代表当前定价版本，costCredits 为正整数，reason。创建并启用下一版，不覆盖历史 |
| `GET /discrepancies`、`GET /discrepancies/{id}` | kind、status、时间；返回 caseId、bizType、bizId、expected、observed、firstSeenAt、lastCheckedAt、status、version、证据摘要 |
| `POST /discrepancies/{id}/recheck` | version、reason。202 返回 caseId 和 CHECKING，异步复查；已在执行返回当前状态 |
| `POST /discrepancies/{id}/escalate` | version、reason。200 转 MANUAL，保留原始证据 |
| `GET /audit` | actorId、action、targetId、时间。按 createdAt、auditId 倒序，不返回任何凭据、支付流水原文或模型请求体 |

**服务端查单**　Campaign 按 `purchase_request.user_id` 限定本人，批量向 Order 读取这一页的订单摘要，内部 `POST /internal/orders/by-purchases` 每次至多 50 个购买编号，校验归属。建单事件尚未完成显示 ACCEPTED。依赖超时标注 `lookupStatus=UNAVAILABLE` 并允许重查，不伪造订单状态。客户端本地历史只保留未确认请求，按 requestId 合并。支付操作仍通过原 Order 接口。

**审核状态**　图片审批复用原审核服务，只允许 PENDING 转 APPROVED 或 REJECTED。作者可通过 `POST /api/assets/{id}/sharing/resubmit` 提交 `{version,appeal}` 申请一次复核，仅本人私有 REJECTED 图片可用，保留历次结论。POST 类型审核按 V5 修订。BLOCK 图片时同事务撤回分享、下架帖子、关闭同款、登记禁用；UNBLOCK 后图片保持私有并回到待审，帖子仍隐藏。POST 解封后回到待审，不自动恢复曝光。所有入口校验当前版本与禁用状态，旧内部入口也不能绕过规则。

## 3. 智能路由

### 3.1 候选集与策略

扩展 [CreationTaskController](../lingcanvas-ai/lingcanvas-ai-creation-service/src/main/java/com/lingcanvas/ai/creation/CreationTaskController.java) 的报价检查，将现在按模型固定匹配渠道的分支收敛到路由服务。报价和调度共享能力校验，实际槽位在领取时竞争。

- 新增 `GET /api/models/{id}/capabilities`，按本人资格返回 `{modelId,mode,sizes,maxPromptLength,strategies,maxBatchSize}`。mode 为 DEMO 或 LIVE。旧客户端沿用固定策略。工作台仅在有多个兼容候选时展示“自动、速度优先、成本优先”。成本指平台预估成本，用户点数取决于已确认报价。
- 在单图、批次预览和创建中增加可选 `routingPolicy=FIXED|AUTO|FAST|ECONOMY`，参与摘要，缺字段保持旧摘要。已受理任务保存策略与能力版本。一个批次的子项可在同等能力的授权渠道之间独立选择。
- 候选必须同时满足同一逻辑模型、输出规格、地区与账号授权、模式、路由启用、适配器可用、预算、断路状态和有效槽位。401 本地演示与 402 万相不互为后备。无合资格路由时新请求返回 `404 MODEL_UNAVAILABLE`；临时无槽位时队列等待，不拒绝有效报价。
- **第一级按模型选用户与任务**　当前 [TaskQueue.next](../lingcanvas-ai/lingcanvas-ai-creation-service/src/main/java/com/lingcanvas/ai/creation/TaskQueue.java) 优先恢复旧尝试，新任务先尝试 402 再尝试 401。V6 保留旧尝试的恢复路径，新任务按逻辑模型轮转。每个 modelId 维护一套虚拟时钟和用户进度，同一模型下的多个渠道共享。沿用原加权算法和到达位置，同一用户内按 next_run_at、task_id 领取。批量项和单图各占一次领取机会。
- **第二级为已选任务挑渠道**　只在同模型合格渠道中执行下表策略。当前用户无可用个人名额、槽位或预算时跳过，继续查其他可运行用户或模型。单轮最多检查 16 个候选，保留轮转游标从下一候选继续，扫描到底再从最早可运行者开始，防止不可运行的队首长期阻塞。跳过、事务回滚和影子计算均不推进用户进度。
- **两层共用一次领取提交**　先锁逻辑队列时钟与用户进度，再条件领取任务、个人及渠道槽位并预留预算。候选统计在事务外准备，事务内复核。成功提交时才推进模型时钟和用户位置。接管、轮询或交付原尝试不重复计次。事务回滚时本轮释放所有新增占用。

每分钟从最近 10 分钟的已完成尝试生成统计。`etaMs = ceil((同模型待执行数量 + 1) / 有效并发) × 渠道执行时长P50`。有效并发取配置硬上限、物理槽位和已启用 AIMD 窗口的最小值。只在可用槽位大于零时参与选择。样本不足 20 条时用配置基线，界面标注“估算”。同一请求使用同一统计时间点。

| 策略 | 选择规则 |
| --- | --- |
| FIXED | 使用原配置唯一主渠道，按 priority 升序确定 |
| FAST | etaMs 最小优先，再比预估成本 |
| ECONOMY | 单张预计微元最低优先，再比 etaMs |
| AUTO | 最小化 `0.45 × 归一化等待 + 0.30 × 归一化成本 + 0.25 × 错误率`。前两项在候选内按极差归一化，极差为 0 时取 0。错误率为 [0,1]，不含用户取消 |

所有并列按 priority、providerId 升序打破。首次灰度采用影子计算，只存建议选择和实际选择，不切换执行、不额外调用。先以两个隔离模拟渠道验证算法，再在具备第二条真实兼容路由时灰度。缺少条件的真实多渠道验证标为未完成。

### 3.2 领取、限流、结果未知

1. 每次领取在一个短事务内复查任务版本、渠道状态、槽位、预算和租约，落库 attempt、实际渠道、决策快照和预算预留。按平台、渠道、用户顺序锁预算，竞争失败回滚，重新调度。模型请求在事务外。调用授权前再次检查有效期及预算日。
2. 限流 429 沿用 AIMD、Retry-After 与原队列期限，不算作普通故障。配置上限降低时不抢占现有调用。隔离槽位计入占用。停用渠道不清除原凭证。
3. 连续 5 次明确的渠道故障进入 OPEN 60 秒。到期转 HALF_OPEN，同一代只允许一条真实待办探测，成功转 CLOSED 并清零，失败重新打开。迟到旧代反馈不能改变新代状态。参数错误和用户取消不计入，未知结果独立隔离。熔断门槛为初始配置。 熔断使用 `provider_runtime.breaker_epoch`，自适应并发使用 `wan_concurrency.throttle_epoch`。授权时分别记录两者，处理反馈时分别比对。某一代失效仅跳过该控制器的更新，不影响原任务结算和成本核对。
4. 只有证明未发出或上游明确未受理、未计费才允许创建新尝试。保留原 taskId，最多额外切换一次，禁止突破原超时、授权、试用和预算限制。上游可能已受理时保持 UNKNOWN，只核对原 attempt。成功生成后下载失败优先恢复原交付，不再调用模型。
5. 每次尝试按已有 [CostBudget](../lingcanvas-ai/lingcanvas-ai-creation-service/src/main/java/com/lingcanvas/ai/creation/CostBudget.java) 规则独立核算，核算日为 UTC+8。将固定万相估价扩展为适配器返回的有版本估价。未决成本不得按零元统计。真实模型预算耗尽时说明原因，禁止静默改用模拟结果。

## 4. 对账与指标

**对账任务**　每 5 分钟按服务端游标分段扫描，内部扫描固定每页至多 100 条（独立于公开分页），保存上次成功水位并重叠回看 10 分钟。每日再扫全部未决记录，防止旧异常遗漏。Order 和 Pay 各提供受内部认证保护的 `GET /internal/reconciliation/changes` 与 `POST /internal/reconciliation/lookup`，前者按 updatedAt 和 orderNo 增量返回，后者按最多 100 个订单号查当前事实。接口只返回必要订单号、金额、支付状态和时间，用户、点数、履约状态由 Order 补充。禁止跨库写入。

- **增量与复查**　Order、Pay 各自按 `(updated_at,order_no)` 升序扫描，固定本轮截止时间 until，下一页严格大于上页末键。同一毫秒的不同订单均须采集。每页差异与新水位同事务落库，依赖超时保留原水位。首次发现已支付但未满 5 分钟时登记到期复核，防止状态不再更新而漏查。定期复核使用当前事实。
- **Outbox 巡检**　Campaign、Order、Pay 分别提供经过内部认证的 `GET /internal/reconciliation/outbox-anomalies?asOf=…&cursor=…&limit=100`，Creation 通过本地仓储执行相同条件。每 5 分钟从头扫描当前异常集，按状态分段，使用现有 ix_ready 或 ix_lease，以时间和 event_id 为游标。不能只扫 updated_at 增量，旧事件可能在没有新写入时变成超时。
- **异常定义**　FAILED 立即纳入。PENDING 的 next_send_at 早于 asOf 至少 10 分钟，或 SENDING 的 lease_until 已过期至少 10 分钟才计作滞留。依据 [OutboxRelay](../lingcanvas-ai/lingcanvas-outbox-framework/src/main/java/com/lingcanvas/ai/outbox/OutboxRelay.java) 的投递和租约语义判断，deliver_at 是业务消息的定时交付时间。
- **响应与去重**　返回 `{items:[{eventId,topic,bizId,state,attempts,nextSendAt,leaseUntil,updatedAt}],nextCursor,asOf}`，eventId 保留 UUID 字符串。禁止回传 payload、last_error 原文和凭据。以来源服务作为 biz_type、eventId 作为字符串 biz_id。另设内部 `POST /internal/reconciliation/outbox-lookup` 按最多 100 个 eventId 复核。只有确认 SENT 且满足连续复核条件才自动关闭，记录缺失转人工，接口超时保留未决。
- **调度隔离**　专用单线程执行器按来源轮转扫描，连接与读取超时初值分别 1 秒、3 秒。每页跨服务查询均在本地事务外完成。上轮未结束时合并触发，不堆积重复作业。

| kind | 触发条件 | 处理 |
| --- | --- | --- |
| PAID_NO_GRANT | 实付成功超过 5 分钟，履约未完成或缺少对应 GRANT | 比对支付、订单、用户、点数；由原 [GrantRecovery](../lingcanvas-ai/lingcanvas-ai-order-service/src/main/java/com/lingcanvas/ai/order/GrantRecovery.java) 继续恢复，后台不直接加余额 |
| PAYMENT_MISMATCH | Pay 与 Order 金额不一致，或支付成功与已关单冲突 | 立即转 MANUAL，禁止自动补款 |
| TASK_LEDGER | 终态后缺结算、结算方向不符或同时出现两种终态流水 | 只读核验，转人工复核，不凭汇总数字直接改账 |
| FROZEN_OVERDUE | 超过原任务核对期限仍未终态且冻结 | 检查原尝试和租约，由原恢复逻辑处理，不强制退款 |
| COST_UNKNOWN | 已授权尝试 24 小时后实际成本仍未知 | 保留预计成本和渠道凭证供核对，用户结算独立 |
| OUTBOX_FAILED | 按上述 FAILED、PENDING、SENDING 三类条件判断 | 记录来源、事件号和重试次数，按原死信流程处理，网页不开放任意消息重放 |

差异状态为 OPEN → CHECKING → RESOLVED 或 MANUAL。依赖超时留在 OPEN，保存下一次核对时间，禁止将缺少响应判为缺少交易。连续两次间隔至少 1 分钟的完整核验一致才关闭；再次异常重开并记录历史。扫描重启后回收过期的检查租约。网页复查只读取证据，不触发额外模型调用。

**指标口径**　受理按任务创建时点，成功和失败按终态迁移时点，补充 terminal_at，历史缺失单列。队列和冻结为查询时快照。排队时间从创建到首次领取，按首次领取时间选样本，未领取单列。P95 取升序第 `ceil(0.95 × N)` 项。已确认成本按预算日汇总 actual_cost，未决汇总 estimated_cost。无样本显示“暂无数据”，依赖异常显示“暂不可用”。看板每 30 秒刷新，不将不同时间口径相除作为成功率。

## 5. 数据与回退

创作库新增 `21-operations.sql` 与 `22-provider-routing.sql`。复用 ai_model_route、provider_slot、model_cost_ledger、wan_concurrency 和各服务 Outbox。基础表见[创作库定义](../sql/ai/04-creation.sql)。

**其他业务库升级**　新增 `23-reconciliation-indexes.sql`，按库切换并检查索引列序再创建。接入 [Start-Infrastructure.ps1](../scripts/ai/Start-Infrastructure.ps1) 和隔离库建库脚本，先部署索引再启用扫描。旧库连续执行两次，检查索引定义及查询计划。

| 业务表 | 建议索引 | 服务端访问路径 |
| --- | --- | --- |
| `ai_campaign_db.purchase_request` | `ix_user_history(user_id,created_at,purchase_no)` | 本人订单历史，按时间和购买号倒序翻页 |
| `ai_order_db.orders` | `ix_reconcile(updated_at,order_no)` | 订单变更升序增量扫描 |
| `ai_pay_db.payment` | `ix_reconcile(updated_at,order_no)` | 支付变更升序增量扫描 |

**公平调度迁移**　`22-provider-routing.sql` 在创作库新建 `model_dispatch_clock(model_id PK,virtual_position)` 和 `model_dispatch_user(model_id,user_id,dispatch_weight,next_position)`，后者按模型和用户联合主键，权重范围 1–8。补 `creation_task(model_id,status,next_run_at,task_id)` 索引。保留[旧渠道时钟表](../sql/ai/14-creation-fair-dispatch.sql)供回退。

1. 影子期仍由原调度器实际领取，新逻辑只记录候选差异。正式切换前短暂停止新受理和新领取，等待领取事务结束。继续处理已授权回执与结算。
2. 401 的时钟、权重、用户位置映射到模型 301，保留原 dispatch_arrival。模型 302 从零时钟、默认权重开始，为旧待领取任务初始化相同起点，按原就绪顺序打破平局。迁移版本表记录来源和完成标记，重跑不得覆盖已经推进的位置。未来增加渠道不另建模型时钟。
3. 全部实例确认同一调度模式后恢复受理。回退路由策略只将选路改为 FIXED，保持新模型时钟。需要回退旧调度器时先暂停受理与领取，排空旧版无法表示的多渠道任务，按 301 → 401 同步最新时钟与用户位置，再恢复旧路径，禁止两套领取器同时运行。

**创作库变更明细**

| 表或变更 | 关键字段与约束 |
| --- | --- |
| `ops_role`、`ops_audit` | 角色主键 user_id + role，含 expires_at、revoked_at。审计含 audit_id、actor_id、action、target、reason、before_json、after_json、trace_id、result、created_at；脱敏，按 target、时间索引。幂等结果单独存 `ops_command(actor_id,action,request_id)` 唯一及请求摘要 |
| `asset_moderation`、`asset_review_history` | asset_id 主键、blocked、appeal_count、version；审核按 asset_id + share_version 唯一，保存结论、公开与内部理由 |
| `provider_runtime` | provider_id PK、version、breaker_state、breaker_epoch、failure_count、open_until、probe_attempt_id、probe_lease_until、baseline_ms、estimated_micros，运行时变更用条件更新 |
| `route_decision` | attempt_id PK、task_id、model_id、breaker_epoch、throttle_epoch 可空、policy、stats_at、candidate_summary、chosen_provider、shadow_provider、reason_code。只存数值、代号和淘汰原因，按 task_id 索引 |
| `creation_task` | routing_policy 默认 FIXED，capability_version、terminal_at 可空。历史任务沿用旧流程，原万相回执表继续维护 |
| `reconcile_case`、`reconcile_history` | case_id PK，唯一 kind + biz_type + biz_id，biz_id 为可容纳事件 UUID 的字符串，保存 status、version、首次和最近检查时间、证据摘要、租约和 next_check_at。历史追加记录，按 case_id、时间索引 |
| `reconcile_checkpoint` | 按来源服务和扫描类型唯一，保存水位时间、ID 和租约 |

`AI_OPS_WRITES_ENABLED` 关闭后运营只读，内部核对和原恢复作业继续。`AI_ROUTING_MODE=FIXED|SHADOW|ACTIVE` 默认 FIXED，`AI_DISPATCH_SCOPE=PROVIDER|MODEL` 独立控制领取维度。原渠道维度仅允许 FIXED 与 SHADOW。ACTIVE 要求 MODEL 生效。路由回退仅影响新领取，已经授权的尝试仍在原渠道核对。发布前验证原 301/401 和 302/402 组合及历史单图报价。

## 6. 验收矩阵

| 编号 | 必须验证 |
| --- | --- |
| V6-01 | 普通账号直接访问管理 API 返回 403；VIEWER 不能调价，过期审核员不能继续取图，授权变更可追踪 |
| V6-02 | 两名审核员操作同一版本，仅一个生效。下架后旧分享、同款和收藏入口同步失效，解除封禁不自动上架 |
| V6-03 | 两模拟渠道预估耗时 2 秒与 6 秒，成本 8 与 3 微元，错误率相同。FAST 选前者、ECONOMY 选后者、AUTO 选前者。影子模式无新增调用 |
| V6-04 | 连续故障打开熔断，多实例半开只允许一项探测。429 只改变启用的自适应窗口，旧代反馈不能覆盖新状态 |
| V6-05 | 模拟上游受理后断网、重启和迟到成功。原任务仅一次授权，不跨渠道重复提交；用户扣点最多一次，成本仍有证据 |
| V6-06 | 并发调价与提交只允许旧价已受理或新价待确认。下降并发上限不抢占，跨预算日重新校验，已隔离槽位不可复用 |
| V6-07 | 隔离环境构造已付未到账、金额差异及下游不可用。前者恢复后只发放一次，金额差异转人工，断网不误补账。重复复查不改余额 |
| V6-08 | 清空本地记录并换浏览器仍能查到本人订单，未建单和查单不可用显示不同状态，不能查询他人记录 |
| V6-09 | 用固定样本手算金额、P95、待核对成本并与看板核对。关闭管理写入和动态路由后在途任务仍能完成 |
| V6-10 | 同模型两渠道、用户权重相同，模拟一人已达到个人并发上限。另一人仍可获调度。跨渠道共用一套进度，领取失败和已授权尝试接管均不多推进。单独改变熔断代号不会吞掉有效的限流反馈 |
| V6-11 | 同一毫秒写入 101 条变更，首批提交后重启并重叠扫描。无漏单、无重复差异。核对三库查询计划和迁移重跑结果 |
| V6-12 | 四库分别构造失败、过期租约、到期滞留和未到期重试。只报告前三类。单一来源超时不阻塞其他来源，缺失记录不当作已恢复，连续复核成功后关闭 |
| V6-13 | 带旧待领取任务和在途授权执行影子、切换、重跑与回退。权重和位置符合映射，切换期间无重复授权或双重领取 |
