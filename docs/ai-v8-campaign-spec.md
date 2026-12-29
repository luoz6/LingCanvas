# V8 · 限时算力包抢购与库存恢复

2026-12-21 · 设计规格 1.1 · 待实施 · 适用于 Campaign、Order、网关、Web、测试和运维

[现有交易约定](ai-v0-runbook.md) · [目录缓存](catalog-cache.md) · [活动表](../sql/ai/01-campaign.sql) · [预占恢复](../sql/ai/12-campaign-reservations.sql) · [基准压测](../scripts/ai/Test-CampaignLoad.py)

**选定方案为 Redis Lua 预扣库存 + RocketMQ 异步确认。** 活动高峰时，Redis 先筛掉售罄、重复和超过承载能力的请求。获得名额后，Campaign 持久化排队凭证，后台消费者按数据库承载能力逐笔确认库存，再交给已有订单流程。用户关闭浏览器或服务重启后，仍能凭原请求号查到进度和最终结果。

**1.1 修订重点**　明确发送失败与消费失败的恢复责任，约束消息租约和排队期限，补齐幂等、库存重建接管、资源隔离和前端查询协议。第 7 节列出 A01～A23 验收场景，第 8 节给出 V8.0～V8.6 的交付顺序。除明确标注的现状外，以下均为目标设计。

## 1. 上线边界与保证

| 决策 | 约定 |
| --- | --- |
| 适用范围 | 单场活动、每人限购一份、每次扣一份。仅扩展 SECKILL。NORMAL、已建订单、支付和算力履约保持原流程 |
| 受理边界 | 仅当购买请求、排队凭证和待投递事件在同一个 MySQL 事务中提交后返回 202。排队可能失败，只有正式建单后才允许支付 |
| 库存权威 | Redis 决定是否允许排队。MySQL 的条件扣减、用户配额和预占记录决定能否建单。订单与支付终态决定确认销售或释放 |
| 投递策略 | 复用 MySQL Outbox → RocketMQ。首版不再引入 Redis Stream 转发器，避免维护两个待投递队列。Redis 全丢时从持久记录恢复已受理请求 |
| 成本 | 每个新受理仍有一次同步落库，后台仍会更新活动热点行。收益来自提前拒绝和削峰。需要测量新增写放大、排队延迟和最终建单吞吐 |
| 发布控制 | 每个活动只允许 MYSQL 或 REDIS_MQ 一种入口。默认 MYSQL，新场次按活动灰度。禁止 Redis 出错时自动改走另一条扣减路径 |
| 首版范围外 | 库存分桶、跨地域双写、动态增减活动总量、同一用户一次购买多份。运行中改价或修改活动窗口先暂停并核对在途请求 |

**必须始终成立**

1. 同一用户和请求号全局对应一份购买结果，覆盖普通购买和不同活动。相同请求号的不同载荷返回幂等冲突。
2. 同一活动同一用户最多一份有效资格。关单释放后可用新请求号重购，原请求号始终返回原结果。
3. 正式预占与建单事件同事务。没有正式预占不得建单。每个购买号最多对应一个订单，每笔已付订单只发放一次算力。
4. 在同一个数据库一致性快照中，`total = available + RESERVED 数量 + SOLD 数量`，且 `0 ≤ available ≤ total`。QUEUED 尚未扣数据库库存。
5. 任意 202 都可在活动主库定位。查单失败、消息超时和支付结果未知均不构成释放正式库存的证据。故障期间宁可暂停新增请求。

## 2. 从点击到支付

```mermaid
sequenceDiagram
    participant U as 用户
    participant C as Campaign
    participant R as campaign-redis
    participant D as 活动主库
    participant M as RocketMQ
    participant W as Campaign 消费者
    participant O as Order
    U->>C: POST /api/purchases + Idempotency-Key
    C->>C: 鉴权、请求摘要、幂等重放、准入检查
    C->>R: reserve.lua 校验资格并预扣 1
    alt 无名额或活动暂停
        C-->>U: 409 / 429 / 503
    else 获得临时名额
        C->>D: T1 写 purchase_request、排队凭证、Outbox
        D-->>C: 提交成功
        C-->>U: 202 requestId + purchaseNo
        D-->>M: Outbox 投递 ai-campaign-confirm
        M->>W: 至少一次投递
        W->>D: T2 锁凭证，校验配额、价格和库存
        alt 正式预占成功
            D-->>M: Outbox 投递 ai-order-create
            M->>O: 复用建单与关单协议
            O-->>M: 已支付 / 已关闭
            M->>W: 核验订单绑定与终态
            W->>D: T3 确认销售或释放，写同步任务
        else 确定无法预占
            W->>D: T2 标记 REJECTED，写同步任务
        end
        W->>R: 后台按凭证幂等同步状态
        U->>C: GET /api/purchases/{requestId}
        C-->>U: 排队、拒绝、建单中或订单结果
    end
```

T1、T2、T3 是独立的本地事务。图中的数据库投递由现有 Outbox 发布器执行。事务里不等待 Redis、MQ 或订单服务的网络响应。消费者从主库读取持久事实，消息只携带定位和交叉校验字段。

### 2.1 外部契约

沿用 [PurchaseController](../lingcanvas-ai/lingcanvas-ai-campaign-service/src/main/java/com/lingcanvas/ai/campaign/PurchaseController.java) 的请求格式、用户身份和摘要算法。所有业务编号按十进制字符串传输，金额单位为分，时间使用 UTC 毫秒精度。

```http
POST /api/purchases
Idempotency-Key: flash_20261221_001
Content-Type: application/json

{"orderType":"SECKILL","packageId":"101","campaignId":"9001","packageVersion":3,"campaignPriceFen":590}
```

提交成功继续返回 `202 {"requestId":"flash_20261221_001","purchaseNo":"720001"}`。同步响应只表明已持久受理。详情与购买历史共用以下映射，原有响应字段保留，增加可空的 `rejectionCode`。

| 事实 | orderStatus | 客户端行为 |
| --- | --- | --- |
| T1 已提交，T2 未完成 | QUEUED | 显示“正在排队，名额待确认”，禁止付款，不调用 Order |
| 凭证已拒绝 | REJECTED | 显示具体原因，停止轮询，不调用 Order。允许重试时重新取报价、生成新请求号 |
| 正式预占已提交，Order 明确查无订单 | ACCEPTED | 显示“正在创建订单”，沿用现有恢复机制 |
| 已建单 | PENDING_PAYMENT / CLOSING / PAID / CLOSED | 沿用订单及履约状态。仅 PENDING_PAYMENT 可支付 |
| Order 查询超时 | 沿用查询失败语义 | 历史列表保留本地可判断的排队及拒绝结果。禁止把查询异常解释成查无订单 |

```json
{"requestId":"flash_20261221_001","purchaseNo":"720001","orderNo":null,"orderStatus":"REJECTED","fulfillmentStatus":"NONE","expireAt":null,"amountFen":590,"credits":100,"rejectionCode":"QUEUE_EXPIRED"}
```

同步 409 沿用 PRICE_CHANGED、CAMPAIGN_NOT_OPEN、CAMPAIGN_SOLD_OUT、ALREADY_RESERVED、ALREADY_PURCHASED、IDEMPOTENCY_CONFLICT。异步拒绝使用确定的业务原因或 QUEUE_EXPIRED，不能把基础设施超时记为售罄。

| 返回结果 | 服务端语义 | Web 行为 |
| --- | --- | --- |
| 202 | 已提交购买请求，原响应结构不变 | 保存原键和购买号。未取得详情前显示“已受理，正在查询”，不写死 ACCEPTED |
| 409 | 确定的业务拒绝或摘要冲突 | 只清除本次已确定失败的提交。冲突时保留原购买的查询入口。ALREADY_RESERVED 引导查单，ALREADY_PURCHASED 提示已限购 |
| 429 CAMPAIGN_BUSY | 本次未获准入，返回 Retry-After 秒数 | 保留原键，按提示退避。曾有未知结果时先查原购买，不能根据本次限流推断前次失败 |
| 503 CAMPAIGN_ADMISSION_UNAVAILABLE | 未初始化、暂停或依赖故障 | 暂停新增，保留同键重试能力 |
| 503 PURCHASE_RESULT_UNKNOWN、响应丢失 | 同键仍在提交、事务结果不明或本次临时凭证已被回收但尚未核实全局请求结果 | 记为 UNCERTAIN，先查询后同键重试。短暂 404 不代表前次提交失败，禁止自动换键 |

- TradeConfiguration.Errors 保留 Retry-After，验证网关自身限流和代理响应均能被 Web 读取。详情和历史接口对成功与错误响应均设置 `Cache-Control: no-store`。
- 首次查询延迟随机 300～800 ms，随后按 1、2、4、5 秒上限加抖动，Retry-After 为最短等待时间。按请求号合并重复轮询，页面隐藏时暂停，恢复可见后错峰继续，30 秒后提供历史页入口。REJECTED 停止轮询并排除在有效购买查找之外。PAID 继续沿用现有履约进度判断。
- 历史页按原游标取页，先区分 admission_mode。REDIS_MQ 的 QUEUED 和 REJECTED 直接按本地事实返回 lookupStatus=AVAILABLE。NORMAL、旧 MYSQL 和 CONFIRMED 才参与 Order 批量查询，集合为空则跳过 RPC。Order 失败时仅这部分标记 UNAVAILABLE，按原顺序合并。新模式缺失凭证时单条告警并标记不可用，不能误当旧数据。

### 2.2 请求去重与限流顺序

1. 网关保留 Sentinel。服务端校验身份和参数，按现有序列化算法计算 payload_hash。已提交映射按环境、用户号和请求号索引，覆盖 NORMAL 和跨活动重放。只缓存购买号和摘要，不缓存支付状态。
2. 使用有界 Caffeine（首轮每实例 1 万条、60 秒），可选普通 Redis（5 分钟 TTL），不占用交易 Redis。提交后才能回填。命中且摘要相同则重放，摘要不同返回 IDEMPOTENCY_CONFLICT。未命中时合并同键请求，在独立预算内查一次主库唯一索引。查询预算耗尽返回 429，主库不可核实时返回 503。数据库唯一键始终保留。
3. 对新请求先做用户频控。REDIS_MQ 在 reserve.lua 中依次核验同键、活动、资格与余量，最后消耗活动令牌并预扣。MYSQL 沿用原活动桶。把准入拒绝移出数据库事务异常处理块，限流、未开放和售罄不触发通用二次查库。冷请求仍可能有一次幂等读。
4. **保留并发调价与下架重放。** NORMAL、MYSQL 和 T1 事务内遇到唯一键冲突、PRICE_CHANGED、PACKAGE_UNAVAILABLE 或资格冲突时，先结束原事务，再用新主库读核对同键购买。已提交且摘要相同返回原购买号及原快照，摘要不同返回 409，查无记录才返回原业务拒绝。提交结果不明按 2.1 处理。首次查库后若 Redis 已有同键临时记录，优先处理 REPLAY 或 CONFLICT，不能被库存为零掩盖。
5. 只有 Lua 返回 CREATED 的调用者可以用本次临时凭证提交 T1。REPLAY 或 CONFLICT 先核验持久映射，并在 `PurchaseReplay.verifyAfterRollback` 内按 `(user, requestId)` 同键合并。仅有临时记录时返回 503 PURCHASE_RESULT_UNKNOWN，不以尚未提交的摘要作最终裁决。跨活动竞争失败方只回收本次额外凭证。已受理请求在 Redis 故障期间仍可通过主库重放。
6. **V9.2 开放态快速准入与前端未知结果语义。** 开放态 `REDIS_MQ` 跳过首跳冷读，`queueFull()` 在 Lua 前执行，普通 `BUSY`、`SOLD_OUT`、`NOT_OPEN`、`PRICE_CHANGED` 等准入拒绝不追加通用幂等查库（全新键新增核验 SQL 为 0）。若请求在到达活动内映射或 T1 唯一键前已被提前拒绝（如队列满、跨活动旧键、重建后历史释放映射未载入），允许先返回本次准入结果，原已受理购买仍可通过 `GET /api/purchases/{requestId}` 查回。客户端对曾出现超时、丢响应或 5xx 未知结果的提交（`verifyBeforeRetry=true`），后续预查 404 且原键重试遇售罄或调价等 4xx 拒绝时，**不得清除待查记录或自动生成新请求号**，须保留原键核对入口并执行有界退避。

## 3. 活动缓存与 Redis 预扣协议

### 3.1 两类 Redis 的职责

公开套餐、模板沿用 Caffeine、普通 Redis 和 Canal。首轮只缓存无游标、默认 limit、availableOnly=false 的活动首页，实例内合并请求，连同下一页响应头保存。TTL 取 AI_CAMPAIGN_LIST_CACHE_MS（候选 500 ms）和本页最近结束时间剩余毫秒数的较小值，空页只用配置值，非正值不缓存。其他分页继续按原 SQL 并限制回源并发。直插活动后立即读取的回归用例显式配置 0，另测开启缓存后的过期与翻页。

仅缓存目录快照，响应前批量核对运行状态和代次，按槽路由流水线或异步 GET 读取余量，禁止跨活动单条 MGET。REDIS_MQ 仅在 runtime 为 OPEN 且 Redis 代次一致、余量可读时允许继续判断活动时间和库存。否则保留 available 的数据库展示值，返回 admissionAvailable=false，前端禁用抢购。availableOnly 沿用数据库有货过滤语义，前端仍须检查实时准入。开售前预热版本、活动价、点数、时间和总量。T1 和 T2 复核服务端报价。

交易使用独立的 `campaign-redis`。配置 noeviction、内存告警、持久卷和 AOF，明确容量及恢复演练结果。禁止与公开缓存共用淘汰策略。持久化降低恢复成本，恢复依据仍为 MySQL。当前 Compose 只配置了 Redis 镜像和健康检查，部署脚本需补齐这些选项。

### 3.2 键与生命周期

前缀 `lc:<AI_ENV>:flash:v1:{<campaignId>}:`。花括号只包含活动号，同一活动的脚本访问同一 Redis Cluster 槽。Lua 所有键由 KEYS 显式传入，所有大整数 ID 保持字符串，禁止用 tonumber 转换业务编号。

| 后缀 | 类型 | 约定 |
| --- | --- | --- |
| meta | Hash | 当前 epoch、服务状态、商品、版本、报价、起止时间和总量。预热完成前关闭 |
| publish-fence | Hash | 持久保留操作版本、重建编号和目标代次。接管时原子提升版本，快照写入与发布均要求精确匹配。键缺失时先隔离旧写入，再从主库恢复保护状态 |
| e:<epoch>:stock | String | 可继续预扣的非负整数。缺失、格式错误或超过总量立即拒绝并告警 |
| e:<epoch>:users | Hash | userId → reservationId。SOLD 保留，拒绝或释放时按原值删除 |
| e:<epoch>:requests | Hash | userId + requestId → reservationId。当前代除占用态外，**已受理持久拒绝或释放**也保留此映射以供同代重放/冲突提示；仅无主 ABORTED 释放条件删除自身映射。重建快照仅载入 RESERVED 和 SOLD |
| e:<epoch>:holds | Hash | reservationId → 用户、请求号、购买号、摘要、状态、版本及 `releaseApplied` / `persistent` 释放标记 |
| e:<epoch>:pending | ZSet | 按下次核验时间排序的临时预扣，成员为 reservationId |
| gate | Hash | REDIS_MQ 的活动令牌桶，使用 Redis TIME 和独立过期时间。MYSQL 继续使用原 lingcanvas:campaign:admission:<id>，不在已开售活动上切换键 |
| urate:<userId> | Hash | 新模式每用户每活动频控，独立脚本先执行，同活动同槽，闲置 10 秒过期。只为已认证用户和已知活动创建 |

活动运行中核心键不设独立 TTL。旧代次在切换、对账和待处理任务核销完成后异步清理。按最大预占次数含取消重购估算内存，监控 Hash 条数、内存及脚本延迟，设置容量上限。重建时按新旧两份峰值预留空间。 以实测每条凭证字节数乘以累计预占次数估算容量，包含拒绝、取消重购、临时频控键和重建副本。按活动配置最大累计凭证数，在剩余空间不足以容纳重建和终态写入前关闭新增。容量不足时保留数据库待同步任务，禁止淘汰有效绑定换取新名额。

首次开场只允许未发生交易的活动直接按 total 初始化。先在主库建立 PREPARING 配置和唯一代次，再在 Redis 建立关闭的 meta、余量和准入配置。核验活动与套餐版本、时间、总量及用户集合后，先启用 Redis 代次，再把主库切为 OPEN。已开售活动重启不得按 total 重新灌库存，按 5.3 恢复。OPEN 仅表示允许准入，脚本仍校验实际活动窗口。

### 3.3 reserve.lua

- 输入为预期代次、服务端生成的 purchaseNo 和 reservationId、用户、请求号、摘要、商品与报价。使用 Redis TIME 判断半开窗口 `[start_at, end_at)`。先核验键类型、必要字段、代次和同键请求，再检查活动可用性、用户资格、余量与准入额度。
- 返回 CREATED、REPLAY、CONFLICT、ALREADY_HELD、ALREADY_PURCHASED、SOLD_OUT、BUSY、NOT_READY、PRICE_CHANGED、NOT_OPEN。同键命中 `requests` 时，对 `HELD`、`CONFIRMED`、`SOLD` 以及显式标记 `state='RELEASED' && persistent=true && releaseApplied=true` 的持久已释放记录，校验用户、请求号与摘要后返回 `REPLAY` 或 `CONFLICT`（再由服务端核实 MySQL 主库）；无主释放（`persistent=false/nil`）或未完成写入一律返回 `NOT_READY`，禁止无主占位冒充已受理。不同请求命中 users 时核对 holds 归属。SOLD 返回 ALREADY_PURCHASED，HELD 或 CONFIRMED 返回 ALREADY_HELD（HTTP 409 ALREADY_RESERVED）。绑定缺失或矛盾返回 NOT_READY 并告警。
- 校验通过后，一次脚本内写入临时凭证及待核验索引，扣一份库存并绑定用户与请求号。脚本不得遍历所有用户或远程查库。无库存时不创建用户记录。
- Lua 脚本运行时报错可能留下部分写入。发生异常、核心键丢失或 Redis 主节点身份改变时，将受影响活动置为 PAUSED 并核对。客户端超时用原凭证查询，禁止直接再次 DECR 或 INCR。无持久事实的临时名额按第 5 节处理。

## 4. 数据库与消息契约

### 4.1 增量迁移

在 ai_campaign_db 新增可重复执行的迁移，更新初始化、升级和测试脚本。下表使用逻辑字段名，时间字段按 DATETIME(3) UTC，编号按 BIGINT，金额按整分。增加状态 CHECK 和到期扫描索引。

| 对象 | 字段与约束 |
| --- | --- |
| campaign_runtime | campaign_id 主键，mode、epoch、state、updated_at。重建字段 rebuild_id、target_epoch、rebuild_phase、freeze_t3、owner、lease_version、lease_until。状态 PREPARING、OPEN、PAUSED、REBUILDING、ENDED。迁移为既有场次补 MYSQL，创建新场次同时创建运行行。缺行不得隐式开启新入口 |
| campaign_rebuild_audit | 主键 (rebuild_id,step_no)，记录 campaign_id、源和目标 epoch、lease_version、阶段、已覆盖旧代次上界 covered_through_epoch、操作人、原因、时间、校验统计、差异与结论。接管、放弃、发布、解冻均追加记录 |
| purchase_request | 新增 admission_mode，原数据默认 MYSQL。沿用 purchase_no 主键、全局用户请求唯一键、reservation_id 唯一键、snapshot 和 payload_hash |
| campaign_intent | reservation_id 主键，purchase_no 唯一，campaign_id、user_id、epoch、state、reason、accepted_at、confirm_by、create_by、next_check_at、attempts、updated_at。约束 accepted_at < confirm_by，应用校验 create_by 至少晚于 confirm_by 60 秒。索引 (state,next_check_at,reservation_id) 和 (campaign_id,epoch,state) |
| campaign_hold_guard | reservation_id 主键，campaign_id、epoch、decision、created_at。decision 为 COMMITTED 或 ABORTED，用于串行裁决 T1 和孤儿回收。保留至代次永久封存且过期请求不可再提交 |
| campaign_stock_flow | 主键 flow_id，campaign_id、reservation_id、operation、delta、created_at。唯一 (reservation_id,operation)，按活动和时间检索。CHECK 只允许 (RESERVE,-1)、(SELL,0)、(RELEASE,1)。迁移后两种模式统一写流水，旧预占按切换快照建立期初基线，禁止伪造历史流水 |
| campaign_projection_task | 主键 task_id，campaign_id、目标 epoch、reservation_id、target、state、next_check_at、attempts、lease_until、lease_version、last_error、covered_by_rebuild_id。唯一 (epoch,reservation_id,target)，索引 (state,next_check_at,task_id)，另建 (campaign_id,epoch,state) 索引。与业务变更同事务写入 |

复用 campaign_user_quota、campaign_reservation、reservation_exception、outbox_event 和 consumed_event。正式预占表的 RESERVED、SOLD、RELEASED 状态保持原义。排队凭证只允许 QUEUED → CONFIRMED 或 QUEUED → REJECTED。CONFIRMED 表示已经建立正式预占，后续终态由正式预占表记录。

**锁顺序。** 已有活动的所有变更先锁 runtime，再持有其他活动业务锁。消费框架的 consumed_event 去重插入可先于业务锁。配置和模式变更加排他锁，交易加共享锁。单事务只操作一个活动，禁止持有库存行锁时反向申请 runtime 排他锁。异常暂停由独立事务执行，核验原代次后切换。普通购买不取活动锁。

| 路径 | runtime 后的加锁顺序 |
| --- | --- |
| MYSQL 秒杀 | 套餐 → 购买请求 → 用户配额 → 库存 → 正式预占 |
| T1 / 孤儿裁决 | guard → 套餐 → 购买请求 → intent。孤儿分支只裁决 guard 和写同步任务 |
| T2 / 排队过期 | intent → 套餐 → 用户配额 → 库存 → 正式预占。过期分支只锁凭证并写拒绝结果与同步任务 |
| T3 / 订单核对 | 用户配额 → 正式预占 → 库存。可先无锁定位活动，事务内复核归属 |
| 运维变更 | runtime 排他锁 → 套餐 → 活动。运行中的 REDIS_MQ 不允许手工 SQL 改价或改窗口，须先暂停、清空 QUEUED，再受控变更、重新预热并核对 |

### 4.2 T1 持久受理

1. 预扣成功后开启短事务，按活动号对 runtime 加共享锁，校验 REDIS_MQ、OPEN 和原 epoch。活动开关切换使用排他锁。旧路径也必须校验模式，避免旧实例绕过新入口。
2. 插入 COMMITTED 裁决记录。即使客户端超时也不得在新代次复用旧编号。若已有 ABORTED 则回滚，不能重用这个 reservationId。读取有效套餐与活动快照，校验价格、版本、活动状态和数据库当前时间。活动配置变更必须先取得 runtime 排他锁，T1 以读取 runtime 后的最新数据为准。此处不锁库存行，不执行正式扣减。
3. 用同一数据库时间生成 accepted_at，建议 confirm_by = accepted_at + 30 秒，create_by = accepted_at + 120 秒。仅允许活动窗口内受理。已受理且报价有效的请求可跨活动自然结束点确认，仍受 confirm_by 限制。
4. 写入 purchase_request、QUEUED 凭证与 ai-campaign-confirm Outbox。提交成功才返回 202 并回填幂等结果缓存。回填失败不撤销受理。唯一键冲突时回滚，查询原购买并校验摘要，额外临时预扣单独裁决回收。
5. 确定回滚后立即用独立短事务竞争写入 ABORTED 并登记临时释放任务，提交后唤醒同步线程。该次快速回收失败由 5.1 兜底。若 COMMITTED 已胜出，转读已提交结果。若 ABORTED 已胜出且全局结果未明，按 2.1 保留原请求号，不得重用此次 reservationId。
6. 事务超时或连接断开时用新连接核对主库。结果不明保留预扣，禁止直接补库存。锁等待、连接池等待和事务执行均配置有限超时。

### 4.3 RocketMQ 及 T2 正式预占

新增普通主题 `ai-campaign-confirm`，消费组 `campaign-confirm`，生产和消费均属于 Campaign。更新主题创建、订阅、死信重放、服务启动检查、Trade 常量以及 TradeMessages.validate 中按 purchaseNo 校验 bizId 的分支。

```json
{
  "schemaVersion": 1,
  "eventId": "33e8218b-f446-4422-84bd-48793fa07625",
  "traceId": "720001",
  "bizId": "720001",
  "payload": {
    "purchaseNo": "720001",
    "reservationId": "820001",
    "campaignId": "9001",
    "epoch": "7"
  }
}
```

- 沿用 LocalEvents.consumeOnce 及同语义微批去重（`LocalEvents.claimBatch`），将消费去重和 T2 放在同一事务。锁顺序保持 `runtime 共享锁 → intent(按预占号升序) → 套餐共享锁 → 用户配额(按用户号升序) → 活动库存`。**延后围栏判断**：先核对身份与终态，已终态的旧消息可幂等完成，仅对仍为 `QUEUED` 的项应用模式/代次/`REBUILDING`/`PREPARING` 围栏，受围栏项不误写 `consumed_event`。首次投递（默认上限 32）与重试/补投（上限 4，可降至 1）独立分组轮转；已知业务拒绝在事务内逐笔落终态，仅在确认回滚、数据库健康且可归因到单行数据时执行受控二分（最多 5 层、原组共享 12 次尝试预算）；连接/提交未知/共享语法错误立停拆分，可隔离异常可靠写入 `campaign_confirmation_exception` 为 `ISOLATED` 后方可按隔离 ACK。PAUSED 禁止新 T1，允许处理已持久受理的 T2。
- 锁定 QUEUED 后检查确认截止时间、服务端商品版本、价格、活动状态和配额。正常售罄在 Lua 拦截。持有效预扣进入 T2 却发现数据库余量为零，按 CAMPAIGN_SOLD_OUT 拒绝，同时记录库存偏差并触发该场暂停与核验。截止时间与确认操作由同一凭证锁串行裁决。复用现有配额抢占及 RELEASED 后重购规则。用下列条件更新替代单独的热点行 FOR UPDATE 查询。自然结束以受理时刻校验，人工撤销须显式停止确认并给出拒绝原因。
- 成功时同事务写 RESERVED、RESERVE 流水、CONFIRMED、Redis 同步任务和原 ai-order-create Outbox。沿用原 create_by，不从消费时间重新计时。首次查单安排在 15 秒后，最迟不超过 create_by。
- 在 consumeOnce 外层事务中先持有 intent 锁，再用同一 JDBC 事务管理器的 TransactionTemplate（PROPAGATION_NESTED）包住配额和库存变更。业务拒绝异常必须先退出嵌套块触发保存点回滚，外层只捕获明确的业务拒绝，写 REJECTED、reason 和回补任务，连同去重记录一起提交并 ACK。拒绝不写建单消息，不增加数据库库存。
- 以真实 MySQL 集成测试验证保存点。若事务管理器不支持嵌套，提供传入 TransactionStatus 的 consumeOnce 重载并显式管理保存点。禁止用 REQUIRES_NEW 单独提交库存。死锁、连接错误和意外异常回滚整个消费事务，包括去重记录，交由 4.5 重试。

```sql
UPDATE campaign
   SET available = available - 1
 WHERE campaign_id = :campaignId AND package_id = :packageId
   AND package_version = :version AND price_fen = :priceFen
   AND status = 'ACTIVE' AND start_at <= :acceptedAt AND end_at > :acceptedAt
   AND UTC_TIMESTAMP(3) < :confirmBy AND available > 0;
```

零行更新后用当前读核对失败原因，无法确定则重试或隔离。单场消费者并发设上限，按锁等待和提交速率调节。扩容消费者不能消除单行竞争。

### 4.4 T3 订单终态

保留 ReservationEvents 的首次绑定核验、用户配额 → 正式预占 → 库存锁顺序。新模式在这些锁之前取得 runtime 共享锁，用当前代次建立同步任务。首次收到未绑定事件时先查 Order 核对，错误绑定记录异常。

| 确认的订单事实 | 本地操作 | Redis 最终状态 |
| --- | --- | --- |
| PAID | RESERVED → SOLD，配额 SOLD，记录 SELL，不再扣库存 | SOLD，用户继续占用资格 |
| CLOSED | RESERVED → RELEASED，配额 RELEASED，条件回加一份并记录 RELEASE | RELEASED，回补一次并解除原用户绑定 |
| PENDING_PAYMENT、CLOSING、查询失败 | 保留预占，继续核对 | 继续占用 |
| 已绑定订单消失、终态冲突、金额错配 | 写 reservation_exception，告警并核查支付及履约证据 | 不自动修改 |

保留原建单补投和 ai-order-terminate 协议。两分钟到期只触发请求关闭，必须取得订单侧关闭事实才释放正式预占。已付款未发放交给原履约恢复流程。

### 4.5 发送、消费和业务补偿分别由谁重试

以 ai-order-create 为例，生产者使用 Campaign 库的 outbox_event，消费者使用 Order 库的 consumed_event。SENT 表示发布器收到了 Broker 的发送确认，不能据此认定订单已创建。

| 触发条件 | 谁负责下一次尝试 | 事务及状态 |
| --- | --- | --- |
| 发送失败、发送结果未知或发布进程崩溃 | 生产者 OutboxRelay | 从 PENDING 或租约过期的 SENDING 认领原事件。保留 eventId，发送成功改 SENT，耗尽尝试进入 FAILED 并告警 |
| 消费事务遇到可重试的数据库锁异常 | TradeMessages 的 LOCK_RETRY | 沿用最多 3 次尝试和 15～60 ms 随机退避。每次开启全新事务，重新插入消费去重记录 |
| 建单异常或本地重试耗尽 | RocketMQ | 消费者返回 FAILURE，或成功确认丢失后由 Broker 按重试策略重投。超过上限进入死信处理。生产端 SENT 保持不变 |
| 长期缺少业务结果 | 凭证扫描或 ReservationRecovery | 主动核对持久状态及截止时间，满足条件才补投原事件或发起终止。查单异常不能当作订单不存在 |

**第一次建单失败的验收时序**　Order 在同一事务里插入 (order-create,eventId) 和创建订单。若建单抛出普通异常，两项一起回滚，消费者返回 FAILURE。此时没有后台任务扫描 consumed_event。Broker 再次投递时可以重新插入去重记录，建单和去重均提交后返回 SUCCESS。若提交后 ACK 丢失，同一消费组再次插入命中唯一键，直接成功返回。不同 eventId 的同一购买仍由 purchase_no 唯一约束及快照比对保护。

**发布器改造**　保留 afterCommit 唤醒和定时兜底。当前单工作线程、批量 8、默认扫描间隔 2 秒，发送前后分别有数据库更新。新模式每笔成功购买在 Campaign 至少发布两条消息。先测各阶段耗时，再对照试验 4 个发送线程、批次上限 32、扫描间隔 200 ms。按空闲发送槽认领，禁止把已持租约的消息长期排在内存队列中。线程池有界，按主题预留发送额度，未开始的任务在停机或拒绝时释放。所有认领、续租、完成和失败更新均校验 owner 与 lease_version，数据库事务不跨 MQ 调用。

| 主题 | 首轮租约实验值 | 重试和截止规则 |
| --- | --- | --- |
| ai-campaign-confirm | 8 秒 | 发送超时上限 3 秒，失败后按 1、2、4 秒封顶加抖动，原始尝试和重投合计最多 10 次，过 confirm_by 不再发起新尝试 |
| ai-order-create | 15 秒 | 发送超时上限 5 秒，退避不越过抢购 create_by。保留原建单补投次数，普通订单无抢购截止时间 |
| 支付、关单、履约及其他主题 | 保留现有 60 秒基线 | 保留原重试、死信和对账策略，不套用排队期限 |

当前 60 秒租约大于 30 秒确认窗口，通用指数退避上限也达到 300 秒。新主题需在认领和发送前续租两处使用同一策略。Campaign 发布器按主题和 biz_id 批量读取 intent.confirm_by 或正式预占的 create_by，禁止依赖业务消息体中未定义的时间。超过业务截止时间的待发记录以条件更新置 FAILED 并记录 DEADLINE_EXPIRED，排除自动重发和普通重放，已发 SENT 不改。超时或重试耗尽只停止发送，凭证终态由业务事务裁决，禁止发布器直接回补。

## 5. 恢复与对账

### 5.1 三种“超时”分别处理

| 阶段 | 触发条件与动作 | 禁止操作 |
| --- | --- | --- |
| 临时预扣，尚未确认 T1 | 建议 10 秒后从 pending 核验。回收器在主库竞争同一 guard 主键，尝试写 ABORTED。成功提交后才可投递临时释放任务。若 T1 在执行，唯一键等待其提交或回滚。若已 COMMITTED，按持久凭证同步并移出 pending | 单次 SELECT 查不到就回补，或只靠键过期释放 |
| QUEUED，尚无正式预占 | 5 秒后核验原 Outbox。达到 confirm_by 后与 T2 竞争同一 intent 行锁，条件拒绝仍为 QUEUED 的凭证，写 QUEUE_EXPIRED 和回补任务。无需等待 MQ 恢复或发送租约过期 | 让迟到消息复活超时凭证，或向数据库增加库存 |
| CONFIRMED，已有正式预占 | 使用 ReservationRecovery 查询、补投及终止。已建单的支付期限仍由 Order 负责。查询失败持续保留并升级告警 | 按排队期限释放，或因支付回调缺失推断未支付 |

孤儿回收写 ABORTED 与临时释放任务必须在同一个事务中完成，并校验活动及代次。已有 COMMITTED 但缺少对应购买或凭证时暂停并查账。仅在持久状态可恢复后移除 pending 索引。Redis 全丢时不依赖该索引恢复，按 5.3 换代，旧代次未完成的 T1 无法通过 runtime 校验。

**确认消息补投。** 用 intent.next_check_at 控制业务扫描，按 5、10、20 秒累计等待点核对，最多补投 3 次。锁定仍为 QUEUED 的凭证，校验原事件唯一性、主题、eventId 和四个定位字段。PENDING 由发布器负责，SENDING 只能按租约恢复。对 SENT 仍无业务结果或可恢复的 FAILED，在未过期且两类次数都未耗尽时，原行条件更新为 PENDING、next_send_at=数据库当前时间，同事务累加 intent.attempts，不重置发送计数或创建新事件。不能用通用的 300 秒退避阻塞这次核验。缺失、错配或同一事件已登记消费成功却仍为 QUEUED 时隔离告警。

### 5.2 Redis 回补与乱序

同步任务由独立工作线程按租约领取，调用 `apply-result.lua`。输入为活动、目标代次、预占编号、购买号、用户和目标状态。事实来自已提交的任务，接口不接受客户端指定回补量。

1. 比较 meta.epoch，代次不明则挂起。旧任务必须关联已提交的重建覆盖记录才能置为 SUPERSEDED。任务状态更新使用租约版本和当前状态条件，禁止迟到的工作线程覆盖终态。
2. HELD → CONFIRMED → SOLD 均不再扣减。HELD 可以直接进入 SOLD 或 RELEASED，以容忍确认同步延迟。拒绝和 ABORTED 只释放临时预扣。正式释放必须来自 T3 已提交的 RELEASE。
3. 只有占用态首次进入 RELEASED 才加一，先校验余量小于总量。删除 users 绑定前比较 `userBinding == reservation`。**区分持久释放与无主 ABORTED 释放**：有持久购买的拒绝或释放标记 `persistent=true` 并保留当前代 `requests[user:request]` 映射以供后续重放/冲突提示；仅无主 `ABORTED` 释放标记 `persistent=false` 并在 `requestBinding == reservation` 时删除映射以允许原键重新申请。迟到投影不得删除新绑定，重复释放与旧格式（`persistent=nil`）保持幂等兼容，SOLD 与 RELEASED 冲突立即隔离。同步在巡检采集 `ai.campaign.redis.{holds,requests,users,released.mappings,pending}.max` 内存占用指标；重建仍仅将 `RESERVED` 与 `SOLD` 载入新代次，历史释放跨代依靠主库查询与 T1 唯一键。
4. Redis 成功后再将数据库任务标记完成。若进程在两者之间退出，重复执行同一任务。脚本运行错误、数据缺损、溢出时暂停活动并核对，禁止反复重试裸 INCR。
5. 对回补尚未同步的用户允许短暂显示“名额释放中”。系统不能允许旧回补清除新购买的资格。回补事件只恢复可用数量，不重新开启已结束的活动。

### 5.3 Redis 故障、重启与库存重建

出现主从切换、关键键缺失、脚本部分执行、代次异常或已核实库存偏差时，按单场活动执行以下步骤。Redis 不可达时秒杀关闭，原有查单、支付、关单与履约继续工作。

1. **关闭入口。** 在主库以排他锁将 runtime 切到 PAUSED，等待持共享锁的 T1 结束。禁止新 T1 和旧模式旁路。隔离 Redis 旧主写入，存量 T2 继续处理。恢复期间不依据 Redis 余量放行。
2. **清空排队。** 处理所有已提交的 QUEUED，超时凭证按 5.1 拒绝。确认 QUEUED 为零后才允许换代。未正式受理的临时预扣随旧代次废弃。无法确认主库事实时保持暂停。
3. **准备新快照。** 协调者以主库条件更新领取 owner、lease_version 和 lease_until，写入 REBUILDING、rebuild_id、未使用的 target_epoch。Redis 发布控制键记录当前操作版本，快照写入独立前缀。按一致性快照读取 available、有效用户及 RESERVED / SOLD 凭证，核验守恒和配额后分批写入。T3 此时仍可提交。Redis I/O 全部在数据库事务外执行。
4. **冻结与追平。** 协调者以 runtime 排他锁等待已有 T3 退出，校验租约及 QUEUED=0，提交 freeze_t3=true。此后所有正式终态写入、旧代次回收和同步任务新增都受此屏障约束。重新读取冻结后的有效集合与库存，逐项修正目标代次。预算超限按下述接管协议放弃本轮，保持 PAUSED。
5. **发布与解冻。** Redis Lua 校验操作版本、源代次和目标重建编号，只允许当前协调者发布，重复发布同一结果可重入。随后在主库单个切换事务中锁 runtime，复核 owner、租约未过期、lease_version、freeze_t3、target_epoch、QUEUED=0 和校验结果。写入覆盖审计，记录旧代次未完成任务已由此次快照覆盖，更新 epoch、推进操作版本、解除屏障并恢复 OPEN 或 ENDED。任一条件失败则整个事务回滚。新旧两端代次不同期间 T1 一律不可通过。
6. **核销与审计。** 切换事务为该活动写入已覆盖的旧代次上界和 rebuild_id，作为旧任务失效的持久依据。工作线程认领和执行前均检查该记录。切换后按活动及上界分批填充 covered_by_rebuild_id 并将未完成旧任务置为 SUPERSEDED，避免大批量更新延长写屏障。保留操作人、原因、两端校验统计与未决异常。旧订单后续产生的释放按当前代次同步。

**接管协议。** 租约到期只允许竞争接管，T3 不得按本地或数据库时间自行解冻。接管者先在主库条件更新递增 lease_version，保持暂停和屏障，再将更高版本写入 Redis 发布控制键，隔离旧协调者。快照写入和发布脚本均拒绝旧版本，接管者使用新的目标代次，禁止复用半成品。如果 Redis 已发布但主库未切换，先校验实际指针与审计阶段，重新构建或在冻结下校验后完成切换。若放弃，必须先隔离旧写入并确认 Redis 已恢复源代次或已禁用，再由有效持有者在主库推进版本、解除屏障并保持 PAUSED。无法证明写入已隔离时保持关闭并告警。

**屏障期间的消息。** T3 收到终态时回滚消费事务和去重记录，返回 FAILURE，使用独立的 WARN 指标记录预期退避。该行为仍会消耗 MQ 重试次数。到达屏障预算立即发起接管或中止，超出 MQ 重试窗口时由 ReservationRecovery 查单及死信核验接续，禁止将未落库终态直接 ACK。

### 5.4 库存守恒与差异处理

按活动执行以下一致性快照检查，结果应为空。仅对已完成初始化的活动启用。按活动范围分批运行，避免全表扫描影响抢购。

```sql
SELECT c.campaign_id, c.total, c.available,
       SUM(CASE WHEN r.status = 'RESERVED' THEN 1 ELSE 0 END) AS held,
       SUM(CASE WHEN r.status = 'SOLD' THEN 1 ELSE 0 END) AS sold
  FROM campaign c
  LEFT JOIN campaign_reservation r ON r.campaign_id = c.campaign_id
 WHERE c.campaign_id = :campaignId
 GROUP BY c.campaign_id, c.total, c.available
HAVING c.available + held + sold <> c.total;
```

同时检查每一条有效预占与用户配额双向匹配、每个 CONFIRMED 恰有一条正式预占、每个 REJECTED 无建单事件及订单、每次库存变化有且仅有一条对应流水。跨库核对通过现有内部批量查询与对账服务进行，保留各服务的数据边界。

**示例**　总量 100，数据库已售 60、正式预占 20，数据库余量为 20。另有 3 笔 QUEUED、2 笔未完成 T1、1 笔已关闭但尚未同步回补，Redis 余量应为 14。正式确认一笔 QUEUED 后，数据库余量变为 19，Redis 仍为 14。回补任务完成后 Redis 才变为 15。

在线核对时按预占编号对齐，只扣除仍占用 Redis 且未计入数据库有效预占的集合，避免重复计数。跨系统采样有时间差，先复核具体凭证与同步任务。暂停入口并排空在途变更后的严格验收要求 Redis 余量等于数据库余量，用户集合相同。数据库本身不守恒时禁止用 Redis 覆盖，暂停并生成异常工单。

### 5.5 故障处置表

| 现象 | 自动处置 | 恢复条件 |
| --- | --- | --- |
| Redis 超时或内存耗尽 | 停止新增，保护原请求查询，异常命令按凭证核验 | 容量恢复并完成代次及库存核对 |
| T1 提交成功但 HTTP 响应丢失 | 同键从购买表恢复原购买号 | 只能存在一个有效凭证 |
| Broker 停止或 Outbox 卡住 | 保留原事件，降低准入，超时 QUEUED 由数据库扫描拒绝 | 旧事件重放无法复活已拒绝请求 |
| T2 提交后 ACK 丢失 | 消费去重与凭证状态双重校验 | 一份正式预占、一条 RESERVE、一个建单事实 |
| MySQL 不可用或主从切换结果未知 | 关闭新增，冻结不确定回补。以可确认提交历史的主库恢复 | 主库记录与 Outbox 校验通过。若存在已确认事务丢失，先隔离并从备份、日志和订单证据核对 |
| Order 不可用或支付与关单竞争 | 保持 RESERVED，按订单侧终态恢复，支付未知不释放 | 付款后只履约一次，关闭后只释放一次 |
| 死信持续、订单绑定错配、终态冲突 | 建立异常记录并告警，禁止自动改账 | 核实购买、订单、支付与算力流水，记录处理依据并复核 |

所有人工重放使用原业务编号、原消息体和审计原因，按权限执行。补偿前显示影响范围，补偿后重新核对。禁止通过直接修改库存值或清空消费去重表解决异常。 运维路由仅内部开放，网关不转发。暂停、重建、恢复和重放接口同时验证 X-AI-Internal 与独立 X-Campaign-Ops-Key，未配置后者时关闭写入口。记录操作者、目标、原因、期望版本和处理结果，密钥不得进入日志。

## 6. 负载控制与监控

下列数值为首轮实验参数，性能尚未实测。现有默认活动速率 50 次/秒、突发 100、Campaign 连接池 5。保留该组作为对照，不按线程数直接放大连接池。

| 控制项 | 首轮策略 |
| --- | --- |
| 入口 | 网关按实例限流，活动桶跨实例共享。用户按活动初始每秒 2 次、突发 3 次。状态查询与提交分开计量 |
| 排队 | 按实测 T2 稳定提交速率乘以允许排队秒数计算在途上限。计入尚未出 Outbox 的 QUEUED。达到上限返回 429，积压统计不可用时保守关闭新增 |
| 反压 | 最老 QUEUED 超 5 秒减半速率，超过 15 秒暂停新增。连续 3 个 10 秒窗口小于 2 秒且无库存异常后逐步恢复。另监控 ai-order-create 积压，最老超过 30 秒暂停新增 |
| 任务隔离 | 新凭证扫描、同步任务和原 ReservationRecovery 使用独立调度预算。分批 SKIP LOCKED 认领，网络调用不占用数据库连接。超时、重试和租约均有上限 |
| 原恢复任务 | 当前每轮最多 8 × 16 条，轮末等待 2 秒，8 路并发查单。按实际扫描时长和最老积压调度，监测慢查询拖延整批的情况。保留关单与支付核对额度 |

### 6.1 连接、消费与轮询预算

- 以原 Hikari 5 个连接为对照。另测每实例 16 个连接的候选预算，幂等及详情查询 3、T1 受理 4、T2 确认 3、Outbox 数据库操作 2、T3 和恢复 2、其他 2。各类工作在获取连接前通过有界信号量，避免已开启 consumeOnce 后再等额度。全实例预算之和须给其他服务和管理连接留出余量。只在等待和锁指标改善时扩大连接池。
- RocketTransport 按消费组设置可配置并发，Campaign 再按活动限制 T2 在途数。不同业务预留独立处理额度，支付与履约、关单与释放优先于新增受理。冷幂等查询默认并发预算在基线组为 1，扩容组最多 2，均保留至少 1 个详情查询额度。记录拒绝、等待与实际 SQL 次数。
- AI_GATEWAY_STATUS_QPS 当前默认每网关实例 100。按各轮等待人数除以实际查询间隔估算平均 QPS，单独压测首次突发。1,000 个用户集中在 500 ms 内发起首次查询时，窗口内平均约 2,000 次/秒。抖动不能代替容量规划。按测得的查单能力调节首次窗口、Retry-After 和网关配额，查询过载时优先放慢客户端，不能直接把压力转移给主库。
- 每 10 秒观察锁等待、连接池排队、最老待确认、建单 P99、回补和履约积压。阈值由基线报告确定。持续超预算则下调新增放行率，达到暂停阈值时停止新增。至少连续 3 个健康窗口再逐步增加速率，库存异常需核对后显式恢复。

### 6.2 观测与告警

监控使用 Micrometer。分别记录 Lua 延迟与拒绝原因、冷幂等查询次数、T1/T2 提交延迟、锁等待、连接池等待、受理到确认及建单延迟、最老 QUEUED、Outbox 最老未发、死信、回补积压、孤儿数、库存差异和暂停时长。区分成功、业务拒绝、限流、系统异常，禁止只报告快速拒绝后的总 QPS。

指标标签只使用模式、阶段和有限原因枚举。活动号、购买号、预占号、订单号、eventId、traceId 记录在受控日志，禁止把用户和请求号放入指标标签。已验证超卖、重复履约、库存不守恒或已受理凭证丢失立即告警并停止受影响活动。超时补偿、积压和死信进入运维告警。

## 7. 验收计划

### 7.1 正确性与故障注入

仅在隔离环境运行。每个场景保存请求号、数据库快照、消息记录、时间线、恢复耗时和最终断言。覆盖多实例并发和乱序，故障恢复后至少再运行一轮扫描验证幂等。

| 编号 | 注入方式 | 必须通过的断言 |
| --- | --- | --- |
| A01 | 100 个并发请求争抢最后一份 | 最多一个有效预占，库存无负数，所有 202 均可查询 |
| A02 | 同用户同键重试、同键改载荷、跨活动同键、同用户不同键 | 同键同载荷返回原购买号，冲突不产生第二笔购买，额外临时名额最终释放 |
| A03 | 开售前、截止边界、临近结束排队、改价 | 活动窗口按数据库受理时间判断，跨自然结束仍按约确认，不按新价格静默成交 |
| A04 | Lua 后退出、T1 持锁时启动回收、T1 后断开 HTTP | COMMITTED 与 ABORTED 只能有一个，已提交请求可恢复，孤儿最终回补一次 |
| A05 | 停止 MQ 超过 confirm_by，再重放旧确认消息 | 排队可超时拒绝，查单不永久显示建单中，恢复后无幽灵订单 |
| A06 | 同一事件重复消费、不同事件号重放同一业务、T2 提交后崩溃 | 一条正式预占、一次条件扣减、一个建单事实 |
| A07 | 付款与关单同时到达，未绑定时先收到关闭消息 | 未确认不释放，最终只销售或释放一次，支付成功只到账一次 |
| A08 | 回补成功后进程退出，再次投递并与新购交错 | 回补只加一，原消息不能删除新用户绑定 |
| A09 | 清空隔离 Redis、切主、重建时再崩溃、旧代次任务迟到 | 所有已受理请求可恢复，旧代次无权修改新库存，重建后数量和用户一致 |
| A10 | 注入错误键类型、模拟 Redis 写入异常、耗尽连接池 | 新增受控拒绝，不盲目回补，恢复后守恒 |
| A11 | Order 慢响应、首次查单失败、建单消息延迟超过两分钟 | 保留未知预占，确认终止后释放，迟到建单不可支付 |
| A12 | 两个 Campaign 实例并发切换模式，重建期间订单关闭 | 无并行扣减入口，终态不会丢失，旧消费者不能越过屏障 |
| A13 | 普通购买、老活动、历史分页、页面刷新和目录缓存失效 | 原协议兼容，拒绝原因可见，排队阶段不可付款，游标与响应头正确 |
| A14 | 发布器认领确认消息后崩溃，另测发送成功未标 SENT | 健康恢复后在确认期限内重新认领，重复发送只生效一次。若跨过期限，凭证拒绝且迟到消息无效 |
| A15 | 同键并发时调价、下架，覆盖 NORMAL、MYSQL、T1 | 同摘要重放原号和快照，改载荷返回冲突。单纯活动限流无二次读库 |
| A16 | T2 配额变更后业务拒绝，另测 Order 插入 consumed_event 后建单异常 | 前者局部回滚且拒绝与去重提交。后者整笔回滚，生产端保持 SENT，在业务补投未触发时仅靠 Broker 重投建单一次 |
| A17 | 暂停重建协调者直至租约过期，在 Redis 发布前后各接管一次 | T3 不自行解冻，旧持有者不能发布或切换。旧任务能追溯覆盖审计，解冻后新释放准确回补 |
| A18 | HTTP 与 T2 同时耗尽各自额度 | 新增受控拒绝，支付、关单、查单和补偿仍能推进。无占用连接等待工作许可的任务 |
| A19 | 1,000 个用户集中查进度，注入网关及服务端 429 | 实际客户端遵守 Retry-After、退避和同键恢复。状态响应 no-store，记录分窗口查询峰值 |
| A20 | 取消重购扩大凭证数，逼近 noeviction 上限 | 新增先关闭，终态与回补仍有预算。恢复后无缺失凭证，能够完成双份重建 |
| A21 | 长时间 MQ 积压后恢复，穿插支付与关单 | 新增减速、暂停、分阶段恢复，核心终态不饿死。死信与过期请求均可追踪 |
| A22 | 全页本地凭证、混合页和 Order 故障，切换活动暂停状态 | 空集合不发 RPC，混合页只降级需查单项，游标不变。REJECTED 停轮询，暂停时按钮不可用 |
| A23 | T1 确定回滚与孤儿回收并发，交错用户重新抢购 | 只有一个 ABORTED 裁决和一次回补，旧释放不清新绑定。成功快速回收不等待 10 秒扫描 |

### 7.2 性能与容量

扩展 [Test-CampaignLoad.py](../scripts/ai/Test-CampaignLoad.py)。原脚本按“剩余库存 + 受理数 = 总量”验收，新增模式必须先按购买号跟踪 QUEUED、REJECTED、正式预占、已售和释放，再验证守恒。不能把 202 数当成成功订单数。

1. 固定硬件、数据库、网关实例和限额，分别跑 MYSQL 与 REDIS_MQ。基线为 10,000 个不同用户竞争 1,000 份库存，包含突发和持续负载。另跑售罄后 10,000 次请求、重复用户、取消重购、多活动并发与重启。
2. 在隔离环境逐级调整网关和活动速率，分别报告入口到达量、429、409、503、未知结果、202、最终建单和最终支付。单独测足量库存条件下的持续吞吐，防止提前售罄掩盖热点行瓶颈。每档预热后至少重复 3 次。
3. 记录请求并发、到达速率、压测端资源、实例数、JVM、连接池、Redis 内存、MySQL 每秒语句数、锁等待、Outbox 与 MQ 积压、确认和建单 P50/P95/P99、故障后恢复时间。分别统计成功与失败样本。 分别测单线程与有界并发 Relay 的成功发送速率、认领等待、租约过期和重复投递。同一批活动同时模拟真实的详情轮询，保留不轮询对照组。若每秒正式确认 N 笔且无拒绝和重投，Campaign 稳态至少需要每秒发送 2N 条消息，另计其他主题和重试余量。
4. 建议首轮健康负载门槛为受理 P99 ≤ 300 ms、受理到正式预占 P99 ≤ 2 秒、受理到建单 P99 ≤ 5 秒、无排队过期。相同负载下售罄及限流拒绝不进入库存写事务，限流导致的额外幂等查询为零。强制故障场景单独评估恢复结果。
5. 硬性门槛为零超卖、零重复有效资格、零重复回补、零重复到账、零不可追踪的 202。排空后无未解释的库存差异或悬挂凭证。若健康负载下新模式未改善受理延迟或数据库热点等待，或最终建单能力下降，保留 MYSQL 默认模式并记录原因。

## 8. 实施与回滚顺序

| 里程碑 | 变更范围 | 放行条件 |
| --- | --- | --- |
| V8.0 基线 | 修正重复查库、保留幂等重放，活动首屏缓存、监控和旧模式基准 | 原有 -Verify、目录与交易回归通过，记录实际瓶颈 |
| V8.1 消息与资源 | 有界并行 Relay、主题租约、消费并发、连接预算 | 通过发布器崩溃与连接隔离专项测试，报告单线程对照结果 |
| V8.2 预扣受理 | 增量迁移、预热、Lua、T1、guard、快速回收、确认主题与排队扫描 | 隔离环境验证幂等及超时，未启用生产入口 |
| V8.3 正式交易 | T2 保存点、建单、T3、同步任务、消费失败重投 | 验证去重回滚、乱序、重复及关单并发 |
| V8.4 故障恢复 | 库存流水对账、重建、版本隔离、接管和审计 | 重建中断后可恢复，旧代次无法写入 |
| V8.5 客户端与运维 | 查询契约、轮询、运维鉴权、动态准入 | 全链路验证旧客户端兼容范围，完成客户端升级后才允许开放 |
| V8.6 验收与灰度 | A01～A23、性能对照、故障和回滚演练 | 硬性门槛全部达标后仅开放单个小库存场次，完整结算与核对后再扩量 |

**实现入口**

- Campaign 的 PurchaseController、PurchaseHistoryController、CatalogController、CampaignAdmission、CampaignReservations、ReservationEvents、ReservationRecovery。新增预扣脚本、确认消费者、临时凭证回收、同步任务及重建协调器。
- 共享框架包括 Trade、TradeMessages、TradeConfiguration、RocketTransport、[LocalEvents](../lingcanvas-ai/lingcanvas-outbox-framework/src/main/java/com/lingcanvas/ai/outbox/LocalEvents.java) 和 [OutboxRelay](../lingcanvas-ai/lingcanvas-outbox-framework/src/main/java/com/lingcanvas/ai/outbox/OutboxRelay.java)。复用建单与支付协议。
- sql/ai 增量迁移纳入 Start-V0.ps1 停服升级，覆盖 Campaign，禁止旧实例绕开 runtime。同步更新 local-offers.sql、Test-Trade.ps1 和 Test-CampaignLoad.py 的直插活动逻辑，补齐运行行。更新 [compose.yaml](../deploy/ai/compose.yaml)、[compose.production.yaml](../deploy/ai/compose.production.yaml)、环境变量、发布与初始化脚本。Start-Infrastructure.ps1 新建确认主题，[Replay-Outbox.ps1](../scripts/ai/Replay-Outbox.ps1) 注册 ai-campaign-confirm 路由，生产端和消费端均为 campaign，组 campaign-confirm，业务键 purchaseNo。
- Web 更新 types/api.ts、api/http.ts、CreditsView、PurchaseProgressView、PurchaseHistoryView、stores/credits.ts、stores/catalog.ts、CampaignTicket.vue、catalogMeta.ts 和 errorMap.ts。测试脚本覆盖模式选择、异步结果统计、轮询、缓存开关和故障断点。

**回滚顺序**　先关闭新活动的 REDIS_MQ 准入，保留查询、消费、同步、终态和恢复任务。等待排队凭证完成确认，或在确认期限到达后按状态拒绝，核对正式预占、待投递、死信和库存。首版对已开售场次保持原模式至结算，后续新场次使用 MYSQL。排队数据仍可查询期间保留兼容读取能力与增量表，禁止直接回滚到无法识别新凭证的旧二进制。变更报告附上模式、代次、时间、校验结果与回滚演练记录。
