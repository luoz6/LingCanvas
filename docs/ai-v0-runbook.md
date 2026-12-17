# LingCanvas · 灵绘 AI 本地启动、购买与创作验证

已实现 [V1a 设计](./ai-creation-v1-v2-design.md)中的应用目录、权益包、普通购买、模拟支付、算力发放、创作任务冻结与结算、本地演示出图和 MinIO 私有下载。Compose 项目名为 `lingcanvas-ai-v0`。默认使用本地演示渲染器，另提供默认关闭的万相试用接口。

## 运行

在仓库根目录使用 PowerShell 7.2+，准备好 JDK 17、Maven 3.8+ 和 Docker Desktop 的 Linux 容器环境。首次使用需要拉取镜像和 Maven 依赖。

```powershell
./scripts/ai/Start-V0.ps1 -Verify
```

脚本在 [部署目录](../deploy/ai/compose.yaml) 生成 Git 忽略的 `.env`，为各库生成随机密码、服务间访问密钥和对象存储凭据。请保留该文件与数据卷的对应关系。首次初始化由 MySQL 执行建表脚本，V1a 创作初始化脚本会在每次启动基础设施时以幂等方式应用。启动时会补齐[本地演示数据](../sql/ai/06-local-catalog.sql)，同编号已有数据保留原值。默认提供两个应用和三档套餐，金额和点数仅用于本地联调。

从旧目录迁移时，先停止旧 Compose 项目并保留原卷。在 `deploy/ai/.env` 配置 `LC_VOLUME_PREFIX` 为已有卷名中 `_mysql-data` 前的前缀。启动前核对 MySQL、Broker、对象和回执卷，不要同时运行两套实例。新装无需配置。Redis 会话随容器重建失效，需重新登录。

脚本只重建 `lingcanvas-ai-v0` 项目下的应用容器。重新打包前会停止这七个应用，避免正在使用的 JAR 被覆盖。未加 `-Verify` 时仍执行登录测试。加 `-SkipBuild` 可使用已经由 AI 构建产出的 JAR。需要自定义 Maven 配置时传入 `-MavenSettings <settings.xml 路径>`。

```powershell
# 构建全部服务
mvn clean package

# 只启动中间件并创建两个测试 Topic 和九个业务 Topic
./scripts/ai/Start-Infrastructure.ps1

# 服务已启动时单独运行购买测试
./scripts/ai/Test-Trade.ps1

# 查看状态和日志
docker compose -f deploy/ai/compose.yaml --profile auth --profile ai ps
docker compose -f deploy/ai/compose.yaml logs --tail 80 gateway user base-data
docker compose -f deploy/ai/compose.yaml logs --tail 80 broker proxy campaign

# 停止本地环境并保留卷
docker compose -f deploy/ai/compose.yaml --profile auth --profile ai stop
```

## 服务与库

| 进程 | 本机入口 | 用途 |
| --- | --- | --- |
| Gateway | [16085](http://127.0.0.1:16085/actuator/health) | 签名注册、登录和下列 AI 接口，用户服务和渠道服务只在容器网络中开放 |
| Campaign | [16101](http://127.0.0.1:16101/actuator/health) | [应用与活动库，9 表](../sql/ai/01-campaign.sql) |
| Order | [16102](http://127.0.0.1:16102/actuator/health) | [订单库，3 表](../sql/ai/02-order.sql) |
| Pay | [16103](http://127.0.0.1:16103/actuator/health) | [支付库，4 表](../sql/ai/03-pay.sql) |
| Creation | [16104](http://127.0.0.1:16104/actuator/health) | [创作库基础表](../sql/ai/04-creation.sql)和[交付暂存表](../sql/ai/07-creation-v1a.sql) |
| MySQL 8 | `127.0.0.1:13316` | 业务库各含 Outbox 和消费记录表，另有[本地登录测试库](../sql/ai/05-local-auth.sql) |
| Redis | `127.0.0.1:16389` | 测试会话和缓存，不传递业务消息 |
| RocketMQ 5.2.0 | `127.0.0.1:18081` | 独立 gRPC Proxy，容器内地址为 `proxy:8081`。NameServer 和 Broker 不对宿主机发布端口 |
| MinIO | `127.0.0.1:19000` / Console `19001` | 私有图片对象。Creation 核对用户归属和文件摘要后返回图片 |

新服务使用普通 JDBC 数据源。V0 在 Docker 网络内通过固定服务名连接现有 Gateway、User 和 Base Data，关闭 Nacos 注册。AI 服务未启用分片。默认 Maven 构建包含全部 AI 服务、用户、基础数据和网关，兼容 `-Pai`。

## 网页注册和登录

本地服务启动后，在仓库根目录运行 `./scripts/ai/Initialize-WebAuth.ps1`，再运行 `npm --prefix lingcanvas-web run dev`。初始化脚本在本地 MySQL 创建网页渠道，将签名私钥写入已被 Git 忽略的 `lingcanvas-web/.env.bff.local`。重复执行可在重建数据库后恢复渠道。已有自定义配置时跳过初始化。

打开 [灵绘](http://127.0.0.1:5173/)，点击「登录」再选「注册账号」。填写以 1 开头的 11 位手机号和 8 至 128 位非全空白密码，注册后自动登录。手机号仅作为账号标识，未验证号码归属。新密码以加盐 PBKDF2 哈希保存。已有账号继续使用原密码登录。

浏览器只向同源 `POST /bff/auth/register` 或 `POST /bff/auth/login` 发送 `mobile` 和 `password`。Vite 的服务端插件负责签名并转发到 `/lingcanvas/user/user/register/phone` 或 `/lingcanvas/user/user/login`。注册的签名内容额外包含 `"operation":"register"`。静态部署时须一并部署提供这两个端点的服务端。

本地 AI 网关的 `ai-login` 路由只接受签名 JSON 请求。外层传 `code`、`sign` 和一个业务字段，推荐使用 Vue 的 `businessBody`，也支持 V0 的 `body`。业务字段的值是序列化后的 JSON 字符串，内部 `code` 必须与外层一致。按原字段名拼接 `businessBody=<原始 JSON 字符串>&code=<渠道号>` 或 `body=<原始 JSON 字符串>&code=<渠道号>`，对 UTF-8 字节做 SHA256withRSA 签名，结果用 Base64 编码。签名后不能再次格式化业务 JSON。

两种报文都使用渠道的 `sign_public_key` 验签。旧 V0 测试渠道如果只配置了 `data_public_key`，需补充对应签名公钥。测试脚本会自动生成两套独立密钥。不要在浏览器或 `VITE_` 环境变量中配置签名私钥。旧 Vue 的未签名开发模式无法直接访问该路由。

## 购买与到账接口

访问网关 `http://127.0.0.1:16085`。登录后的业务请求使用 `code` 和 `token` 请求头。网关读取登录态并写入用户身份，前端不传用户编号或内部密钥。以下接口直接返回 JSON。

| 请求 | 行为 |
| --- | --- |
| [GET /api/applications](http://127.0.0.1:16085/api/applications) | 公开应用目录和按展示顺序排列的模型编号 |
| [GET /api/packages](http://127.0.0.1:16085/api/packages) | 公开套餐编号、版本、金额（分）和算力点数 |
| `POST /api/purchases` | 增加 `Idempotency-Key` 请求头，提交下方 JSON。返回 202 和请求号、购买号。相同用户同号同参数返回原记录，不同参数返回 409 |
| `GET /api/purchases/{requestId}` | 先查本人购买记录，再向订单服务查进度。未建单时返回 `ACCEPTED`。内部查询异常返回 503，保留原号稍后再查 |
| `POST /api/orders/{orderNo}/payments` | 不传请求体。服务端核实归属、金额和 15 分钟支付窗口。支付成功后继续查询购买进度，直到 `PAID` 且 `GRANTED` |
| `GET /api/credits` | 查看本人的可用、冻结、累计发放与消耗。未入账的新用户返回全零 |
| `GET /api/credits/ledger` | 查看本人最近 50 条流水，按创建时间倒序 |
| `GET /api/models/{modelId}/quote` | 读取当前有效算力报价版本 |
| `POST /api/tasks` | 传入 `Idempotency-Key` 和模型、报价版本、提示词。受理时原子冻结算力并返回任务号 |
| `GET /api/tasks` | 查看本人最近 50 个任务及其作品编号 |
| `GET /api/tasks/{taskId}` | 查询本人任务状态和私有资产编号 |
| `POST /api/tasks/{taskId}/cancel` | 仅排队中任务可取消并返还冻结算力，已开始任务返回现状 |
| `GET /api/assets/{assetId}` | 校验资产归属后返回私有 PNG 下载 |

```json
{"orderType":"NORMAL","packageId":"201","packageVersion":1}
```

推荐传入目录返回的 `packageVersion`。版本号只能是 JSON 正整数，浮点数、数字字符串和非正数在幂等检查前返回 400。版本过期时返回 409 和 `PRICE_CHANGED`，重新确认套餐后换新请求号。未传版本时按受理时的有效价格建单。所有业务编号按字符串处理。

本地四个服务使用 Spring RestClient 进行有超时限制的内部查询和模拟支付调用。仅 Compose 的 Pay 服务打开 `AI_MOCK_PAYMENT`。模拟渠道没有真实扣款，提交、成功记录和支付事件同事务落库。异步依次经过 `ai-order-create`、`ai-payment-confirmed`、`ai-order-paid`、`ai-credit-granted`，消费者把处理记录和业务写入放在同一事务。

创作流程使用 `ai-task-ready` 提醒调度器，周期扫描作为补偿。算力冻结与任务及就绪 Outbox 同事务提交。本地演示生成器从提示词绘制 768×768 PNG，成功后将冻结转为消费，明确失败会返还算力。任务和下载接口都从 Gateway 登录态读取用户编号。

### 生成并下载一张演示图片

1. 登录并完成购买，确认可用算力足够。调用 `GET /api/models/301/quote` 读取版本和点数，初始报价为 10 点。
2. 用新的 `Idempotency-Key` 向 `POST /api/tasks` 提交下方 JSON。`modelId` 和 `prompt` 必须是 JSON 字符串，提示词长度上限为 2000，宽高省略时均为 768。收到 202 后保存 `taskId`。若返回 409 和 `PRICE_CHANGED`，先向用户展示响应中的 `quote`。余额不足会返回 `INSUFFICIENT_CREDITS`。

```json
{"modelId":"301","pricingVersion":1,"prompt":"山间的晨光"}
```

3. 查询 `GET /api/tasks/{taskId}`。状态为 `SUCCEEDED` 时，取 `assets[0].assetId`，带登录请求头访问 `GET /api/assets/{assetId}` 保存 PNG。演示图的颜色和图形由提示词摘要决定，当前没有语义生成能力。
4. 本地 MinIO 使用固定摘要的 `elestio/minio` 镜像和独立卷。对象存储账号保存在本机 `.env`，仅用于本地联调，前端只访问网关。上传后回读校验 SHA-256，下载时再次核对。

### 可选的万相 2.2 Flash 试用

模型 `301` 永远使用本地渲染。模型 `302` 仅供指定用户通过报价和任务接口试用，不在公开应用目录展示。默认关闭，未启用或用户不匹配时查询和新提交返回 404。启用后会把提示词发往阿里云百炼北京地域并可能产生费用。当前仅通过本地模拟响应测试。

使用项目专用的[百炼工作空间及 API Key](https://help.aliyun.com/zh/model-studio/text-to-image-v2-api-reference)。以下变量通过本地环境或 Git 忽略的 `deploy/ai/.env` 提供，修改后重新创建 Creation 容器。勿将密钥写入仓库或前端。

| 配置 | 含义 |
| --- | --- |
| `AI_WAN_ENABLED` | 默认 false，仅控制新受理和领取排队任务。停用时保留原工作空间和密钥，已受理的上游任务仍可查单 |
| `AI_WAN_REVIEW_KEY` | 默认空，关闭人工操作。按需单独配置至少 32 个字符的随机值，仅限运维 |
| `AI_WAN_WORKSPACE`、`AI_WAN_KEY` | 北京工作空间 ID 和对应 API Key |
| `AI_WAN_USER` | 唯一允许试用的登录用户数字 ID |
| `AI_WAN_MAX_TASKS`、`AI_WAN_BUDGET_FEN` | 累计受理数和预估预算上限，默认均为 0。仅试一张可分别设为 1 和 14 |

先查 `GET /api/models/302/quote`，再按上文提交 `modelId="302"`，提示词最多 500 个 UTF-16 单位，每次生成一张 768×768 PNG。初始用户价格为 10 点。按[北京地域价格表](https://help.aliyun.com/zh/model-studio/model-pricing)每次预估 14 分，实际费用以供应商账单为准。计数存于 `wan_trial`，按整个数据库累计，重启和换用户不会重置。受理后取消、拒绝或失败仍占试用额度。客户端重放原请求号只返回原任务，上游 429 后由系统安排的新尝试单独占试用额度。新任务达到任一试用上限时返回 409 `TRIAL_LIMIT`。

**提交与恢复。** 每个尝试只授权一次，写请求体前再次校验租约。未授权即过期会解冻。已授权但提交结果不明会保留冻结和槽位，进入 `UNKNOWN`，禁止重新发起出图。收到响应后先写 Compose 的 `wan-receipts` 卷，再独立提交到 `wan_receipt`。数据库写入失败时每 15 秒扫描重放，成功后删除文件。独立运行可通过 `AI_WAN_RECEIPT_DIR` 指定持久目录，默认 `./data/wan-receipts`。不要删除未重放的文件。若进程在收到响应前或落盘前退出，需要向百炼核对。

**查单与交付。** 按保存的工作空间每约 5 秒查询一次，连续 120 轮未结束时转入隔离核对。空间不匹配、缺少密钥或上游返回 UNKNOWN 时也会隔离。升级前的旧尝试缺少空间记录，需查证后再恢复。排队任务若找不到原用户与工作空间匹配的渠道，将按排队超时规则退款。生成成功时同事务保存临时地址、记录用量并释放槽位。自授权起最多保留地址 24 小时，下载和上传各最多尝试 5 次，间隔 2、4、8、16 秒。下载落库或最终失败后清除临时地址。交付失败会返还用户算力，供应商成本继续核对。

### V2 限时抢购

公开的 `GET /api/campaigns` 列出已启用且未结束的活动，按开始时间和活动号升序返回数组。使用 `limit` 指定每页大小，范围 1 至 100，默认 100。响应有下一页时会包含 `X-Next-Campaign-Start` 和 `X-Next-Campaign-Id`，下一次请求分别作为 `afterStartAt` 和 `afterCampaignId` 同时传回。希望跳过售罄活动时，在每页都传 `availableOnly=true`。库存随交易变化，最终以购买结果为准。活动由运营在活动库中配置，开始前即可在目录中查到。

购买继续使用 `POST /api/purchases` 和 `Idempotency-Key`。抢购示例包含活动号和报价版本。

```json
{"orderType":"SECKILL","campaignId":"123","packageId":"201","packageVersion":1,"campaignPriceFen":45}
```

同一请求号重放沿用购买结果。提交时的 `campaignPriceFen` 用于确认用户看到的活动价，订单使用服务端保存的活动价。付款、结果查询和算力到账接口与普通购买一致。待支付订单可由本人调用 `POST /api/orders/{orderNo}/cancel`，接口返回 202 后继续查询订单状态。若支付先成功，订单仍会履约。收到 `409 PRICE_CHANGED` 时重新加载活动报价。遇到 `409 ALREADY_RESERVED` 时查询已有订单。关单并确认回补后，可以用新请求号重购。已买到的用户会收到 `409 ALREADY_PURCHASED`。

活动令牌桶的默认持续速率为每秒 50 次，突发容量为 100。可在 Compose 配置 `AI_CAMPAIGN_RATE` 和 `AI_CAMPAIGN_BURST`。限流使用独立的 `campaign-redis` 实例，令牌不足返回 `429 CAMPAIGN_BUSY`，限流实例不可用时新抢购返回 `503 CAMPAIGN_ADMISSION_UNAVAILABLE`。已受理请求仍可重放和查询，订单消费者继续处理确认与释放。库存不足返回 `409 CAMPAIGN_SOLD_OUT`。

受理后 15 秒开始查单。Order 明确返回无订单时，可在两分钟建单期限内最多补投三次原建单事件，事件号和快照保持原样。查单请求失败时继续保留预占。到期仍无订单时，活动服务按原购买编号请求订单服务登记关闭，迟到的建单事件不会恢复付款。已创建的订单沿用原付款期限与关单流程。

活动服务只以订单内部查询确认首次绑定的订单号。未绑定时收到支付或关闭消息会触发核对，冲突订单号写入 `reservation_exception`。终局处理须匹配绑定的订单号，已绑定订单查不到时继续保留原预占。终止请求已发多次仍查无终态时，缺口同样记录在异常表。

网关 Sentinel 对购买提交、购买查询、支付和取消分别限流，对应 `AI_GATEWAY_PURCHASE_QPS`、`AI_GATEWAY_STATUS_QPS`、`AI_GATEWAY_PAYMENT_QPS`、`AI_GATEWAY_CANCEL_QPS`，默认每实例为 200、100、100、100。被拒绝的网关请求同样返回 429。Redis 的活动桶在多个 Campaign 实例之间共享。

核对每批领取 16 条，最多 8 个并行查单，满批时继续扫，单次最多 8 批。Campaign 的本地 Actuator 提供 `lingcanvas.campaign.recovery.due`、`lingcanvas.campaign.recovery.oldest.due.seconds` 和 `lingcanvas.campaign.order.lookup`，分别记录到期积压、其中最老预占的年龄和查单耗时。

在本地 Compose 运行 `python -B scripts/ai/Test-CampaignLoad.py --restart` 可用 1 万个临时会话竞争 1000 份库存，输出网关繁忙、Redis 繁忙、售罄、受理和批量建单延迟。脚本抽查模拟支付及一次算力发放，重启 Campaign 和 Order 验证原建单恢复。临时认证数据在脚本结束时清理，交易和消息记录留在本地库。用不同 `AI_CAMPAIGN_RATE` 和网关限额重跑时，新建活动使用独立令牌桶。

升级由启动脚本应用 [12-campaign-reservations.sql](../sql/ai/12-campaign-reservations.sql) 和 [13-reservation-recovery.sql](../sql/ai/13-reservation-recovery.sql)。补投 `ai-order-paid` 的活动侧死信时，为补投脚本传入 `-ConsumerGroup campaign-sold`。关单结果对应 `campaign-release`，终止请求对应 `order-terminate`。

### V3a 创作任务加权公平调度

本地演示渠道 401 的新任务按用户的调度进度排序。默认权重为 1，权重越大，每次领取占用的进度越少。例如两个用户持续有待办任务时，权重 3 和 1 的用户分别获得约四分之三和四分之一的领取机会。相同进度先看用户最早的任务就绪时间，再看用户号。同一用户内按就绪时间和任务号领取。渠道 402 继续使用万相试用流程。

任务受理时保存当前渠道进度加一个默认步长，作为固定的调度起点。后续新来的任务有自己的起点，早先受理的任务不会因新用户持续加入而反复后移。领取时按就绪用户聚合排名，再按索引跳过各用户被锁的任务。已有租约接管、下载与交付恢复仍优先处理。

MySQL 在同一事务中领取槽位、创建尝试和更新调度进度，多实例及重启共用。领取事务的最后一步会复核原排队期限。等锁期间到期时回滚尝试、槽位、预算与调度进度，超时扫描负责返还冻结算力。切换到新版时先停止旧版 Creation 实例，再执行 [14-creation-fair-dispatch.sql](../sql/ai/14-creation-fair-dispatch.sql) 和 [15-creation-dispatch-admission.sql](../sql/ai/15-creation-dispatch-admission.sql)。启动脚本会执行迁移，历史任务沿用现有队列时间和用户进度。

用 `AI_CREATION_FAIR_DISPATCH=false` 可恢复 401 原有的就绪时间排序。所有 Creation 实例使用相同配置。需要为某个用户调整权重时，在 Creation 库修改 `creation_dispatch_user.dispatch_weight`，范围为 1 至 8。新用户可按 `provider_id=401`、`user_id`、`dispatch_weight` 插入，已有用户只更新权重字段，保留其进度。

隔离测试使用同一短任务负载对照原排序和加权调度。测试输出小用户等待的 P95、领取间隔数和每秒完成的模拟任务数。部署测量时可用 `creation_task.created_at` 到首个 `task_attempt.created_at` 的差值统计排队等待，按渠道、时段和测试账号分组。

### V3b 万相渠道自适应并发

启动脚本停止 Creation 后会执行 [16-wan-adaptive-concurrency.sql](../sql/ai/16-wan-adaptive-concurrency.sql)。其他部署先停止全部旧版 Creation 实例，再执行迁移并以相同配置重启各实例。窗口和反馈计数存 MySQL，重启或重跑迁移会继承原值。

| 环境变量 | 默认值 | 作用 |
| --- | ---: | --- |
| `AI_WAN_AIMD_ENABLED` | `false` | 启用渠道 402 的自适应窗口。关闭后恢复固定并发 |
| `AI_WAN_AIMD_SUCCESSES` | `8` | 达到此上游生成成功次数，窗口加一。取正整数 |
| `AI_WAN_AIMD_COOLDOWN_SECONDS` | `30` | 降额后暂停升额的秒数。取正整数 |

窗口从 1 开始。可同时运行的任务数受窗口、`ai_provider.concurrency_limit` 和已有槽位限制。本地试用默认只有 1 个槽位，槽位和预算由运维单独配置。正在执行和隔离中的槽位均计入占用。提交接口明确返回 429 时，窗口向下取整减半，最低为 1。每一代窗口只降额一次，只有当前代窗口的成功回执计入升额。冷却只暂停升额，排队任务仍可在窗口内领取。任务遇到 429 时仍按 `Retry-After`、原排队期限和试用预算决定是否重试。

提交 429 按取得窗口锁后读取的渠道硬上限和槽位数计算降额。渠道暂停，或配置上限已达到或低于学习窗口时，成功回执保留原窗口和已累计的成功次数。用户退款后才查到的上游成功只保留原尝试的渠道凭证并释放槽位，不计入升额。

在 Creation 库观察当前窗口、冷却截止时间（UTC）和各状态槽位数。

```sql
SELECT current_limit, success_count, throttle_epoch, cooldown_until
FROM ai_creation_db.wan_concurrency WHERE provider_id = 402;

SELECT status, COUNT(*) AS slots
FROM ai_creation_db.provider_slot WHERE provider_id = 402 GROUP BY status;
```

隔离对照使用 28 个任务，硬上限为 4，模拟上游容量按每轮 `3 → 1 → 3` 变化。AIMD 组每成功 2 次可升额，429 后等到第 2 个后续轮次恢复升额。等待 P95 从入队算到上游受理。

| 模式 | 完成数 | 总轮数 | 每轮平均完成数 | 提交 429 比例 | 等待 P95 |
| --- | ---: | ---: | ---: | ---: | ---: |
| 固定并发 | 28 | 13 | 2.15 | 19/47（40.4%） | 11 轮 |
| AIMD | 28 | 16 | 1.75 | 5/33（15.2%） | 14 轮 |

离散轮次用于比较调度行为。真实渠道的并发和限流仍需用实际工作空间验证。

### V3c 作品审核与公开分享

升级执行 [17-asset-sharing.sql](../sql/ai/17-asset-sharing.sql)，本地由 `Start-V0.ps1` 自动执行。已有作品沿用当前可见性。新作品默认 `PRIVATE / UNREVIEWED`，私有对象仍由 Creation 代理读取。

| 调用者 | 接口 | 行为 |
| --- | --- | --- |
| 作者 | `GET /api/assets/{assetId}/sharing` | 查询 `version`、审核状态、可见性和 `sharePath` |
| 作者 | `POST /api/assets/{assetId}/sharing/submit` | 提交后变为 `PENDING`，继续私有 |
| 运营 | `GET /internal/asset-reviews` | 最早 50 件待审作品，包含作品编号与版本 |
| 运营 | `GET /internal/asset-reviews/{assetId}/image` | 预览待审 PNG |
| 运营 | `POST /internal/asset-reviews/{assetId}/decision` | 保存审核结论、操作人、备注与时间 |
| 作者 | `POST /api/assets/{assetId}/sharing/publish` | 审核通过后生成链接，状态变为 `PUBLIC` |
| 访客 | `GET /api/shared-assets/{token}` | 按当前有效链接匿名读取 PNG |
| 作者 | `POST /api/assets/{assetId}/sharing/withdraw` | 恢复私有并注销原链接 |

作者操作使用登录会话。写入请求传 `{"version":0}`，用当前作品版本替换 0。收到 `409` 时重新查询状态。审核提交使用待审版本，另带 `outcome`（`APPROVED` 或 `REJECTED`）、`reviewer` 和 `note`。每件作品首轮审核一次。审核通过后由作者发布，重新发布沿用原审核结论并生成新链接。

审核接口仅从 Creation 服务调用。设置至少 32 字符的独立 `AI_ASSET_REVIEW_KEY` 后重启 Creation。请求同时传 `X-Asset-Review-Key` 和内部服务的 `X-AI-Internal`。密钥默认留空，运营审核默认关闭。作者仍可查看分享状态和提交审核。

匿名接口每次校验分享状态，存储读取成功或失败后都复核链接。若读取期间撤回，原请求返回 `404`。链接仍有效但存储读取失败时返回 `503`。图片接口的 `404` 和 `503` 不带响应体，并与图片成功响应及分享状态响应一样使用 `Cache-Control: no-store`。已经读取的副本仍由接收方保存。作者始终可从原私有接口下载。匿名读取经网关限流，`AI_GATEWAY_SHARED_ASSET_QPS` 默认为每实例每秒 10 次。

本地 `Test-Trade.ps1` 验证初始作品权限。启动脚本和测试进程使用相同的 `AI_ASSET_REVIEW_KEY` 时，脚本会用本地演示图片验证提交、待审预览、批准、匿名访问和撤回。

### V3d 作品收藏

本地启动会执行 [18-asset-favorites.sql](../sql/ai/18-asset-favorites.sql)。下列接口使用登录会话。

| 接口 | 行为 |
| --- | --- |
| `PUT /api/shared-assets/{token}/favorite` | 收藏当前公开作品，返回 `{"assetId":"…"}`。重复提交沿用原记录和收藏时间，失效链接返回 `404` |
| `GET /api/favorites` | 返回当前用户最近收藏的公开作品，单页最多 50 件。每条含 `assetId`、`sharePath` 和 `savedAt` |
| `DELETE /api/favorites/{assetId}` | 删除当前用户的收藏，返回 `204`。作品撤回后可按已知作品号删除，也可重复删除 |

列表返回 `nextBefore` 时，下一页传 `?before=<nextBefore>`。标识和游标使用字符串，列表响应带 `Cache-Control: no-store`。

收藏保存用户和作品的关系。作者撤回后，列表立即隐藏该作品，已发出的旧分享地址仍按公开访问规则返回 `404`。作者重新发布时，保留的收藏重新显示并使用新链接。图片读取继续通过 `sharePath`，由公开图片接口重新校验。作品删除会清理关联收藏。

`Test-Trade.ps1` 在启用本地审核时验证从发布到收藏、撤回隐藏、重新发布和取消收藏的流程。

### V1b-3 任务接管与渠道隔离

- 使用已有数据库字段。升级后自动隔离此前仍占用槽位的 UNKNOWN 任务。启动前核对历史待处理记录和退款期限，超期任务会在下一次到期复查时返还冻结点数。
- 执行租约为 90 秒，活跃工作线程每 25 秒尝试续约，单次领取超过 5 分钟后停止续约。租约失效后，本地渲染可以接管；万相只核对原尝试，不能重复提交。
- 每 15 秒扫描到期的隔离槽位，间隔由 `ai.creation.isolation-scan-ms` 控制。退款前每 60 秒复查，退款后每 15 分钟复查。原任务号和工作空间可用时只发起状态查询。试用关闭后仍可查询已有任务，验证环境通过模拟客户端隔离外部调用。
- `ai.creation.review-seconds` 默认为 86400，按原授权时间计算。回执核对、隔离查单前后和人工恢复时都会检查期限。已超期且受理情况仍不明确的任务转 FAILED，返还冻结点数，成本保留 PENDING_REVIEW，槽位继续隔离。迟到回执可补齐原任务号供查单使用。若没有任务号，请人工核对。不要直接修改槽位状态或余额。
- 结算等待数据库锁时也会消耗租约。若租约失效，本次结算整体回滚，已验证的交付内容保留给下一位执行者。无需重新提交生成请求。
- 查单推进状态前会在最后一次写入中复核租约。请求体写入前的本地授权失败记为 `NOT_SENT`，回执可以在重启后重放并释放原槽位和预算。明确返回 429 时按 `Retry-After` 推迟下一次领取，缺省等待 10 秒。最多重试两次，受原排队截止时间、试用额度和三级日预算约束。

### V1b-4 日预算与成本对账

本地升级使用 `Start-V0.ps1`。启动脚本在 Creation 工作进程停止后运行 [10-creation-budget.sql](../sql/ai/10-creation-budget.sql) 和 [11-wan-receipt-outcomes.sql](../sql/ai/11-wan-receipt-outcomes.sql)，回填历史预算并新增未发送与限流回执字段。其他部署应先停止全部旧版 Creation 实例，再执行迁移并启动新版。重复执行迁移会保留现有计数。

| 环境变量 | 默认值 | 单位和范围 |
| --- | ---: | --- |
| `AI_BUDGET_PLATFORM_DAILY_MICROS` | 280000 | 全平台每日预算，人民币微元 |
| `AI_BUDGET_WAN_DAILY_MICROS` | 280000 | 万相渠道每日预算，人民币微元 |
| `AI_BUDGET_USER_DAILY_CALLS` | 2 | 每位用户每天的调用次数 |

预算日按北京时间划分。设为 0 可暂停相应范围的调用授权，所有 Creation 实例应使用一致的配置。预算不足的任务保持排队，30 秒后可重试，超过原排队期限会返还冻结。试用累计上限仍独立生效。

查询 `ai_creation_db.budget_daily` 时，`PLATFORM` 的 `scope_id` 为 0，`PROVIDER` 为渠道编号，`USER` 为用户编号。按 `model_cost_ledger.budget_day` 核对当天流水，关联 `task_attempt` 和 `creation_task` 可核对每位用户。

- `actual_cost IS NULL` 的尝试计入预留，用户侧每条为 1 次，平台和渠道侧为 `estimated_cost`。
- `CONFIRMED` 与 `RATE_LIMITED` 计入已用。用户侧每条为 1 次，平台和渠道侧为 `actual_cost`。已确认零费用仍计一次用户调用。`NOT_SENT` 不再占用预留或已用额度。
- 确认账单超出日预算仍按实入账，服务会记录告警并拒绝当天后续授权。请核对原账号、预算日和渠道账单。用户算力退款与该账单独立。

### 万相人工核对

在 `ai_creation_db` 执行以下只读查询。先检查回执卷和未应用的回执，等待重放，再对照百炼的工作空间、时间、任务号、请求号及账单明细。签名地址和提示词无需复制到工单中。

```sql
SELECT t.task_id, a.attempt_id, t.lease_version, t.status, t.heartbeat_at, t.lease_until,
       s.slot_no, s.status AS slot_status, s.version AS slot_version, s.isolated_until,
       w.workspace, w.authorized_at,
       w.reason, a.upstream_task_id, r.upstream_id AS receipt_id, r.request_id, r.applied,
       w.poll_request_id, w.image_count, l.status AS cost_status, l.estimated_cost, l.actual_cost
FROM creation_task t JOIN task_attempt a ON a.attempt_id=t.current_attempt_id
JOIN wan_submission w ON w.attempt_id=a.attempt_id
LEFT JOIN wan_receipt r ON r.attempt_id=a.attempt_id
LEFT JOIN provider_slot s ON s.provider_id=a.provider_id AND s.attempt_id=a.attempt_id
JOIN model_cost_ledger l ON l.attempt_id=a.attempt_id
WHERE t.status='UNKNOWN' OR s.status='ISOLATED' OR r.applied=FALSE OR w.reason='LATE_CONFLICT'
   OR (t.status IN ('SUCCEEDED','FAILED') AND l.actual_cost IS NULL);
```

仅直连 Creation 的 `POST http://127.0.0.1:16104/internal/wan/{attemptId}/review`，网关不开放。请求头 `X-AI-Internal` 和 `X-Wan-Review` 分别使用内部密钥和独立核对密钥。按查询结果填写 JSON，任务编号使用字符串，版本号使用整数。以下仅示意字段格式。

```json
{"taskId":"123","version":2,"action":"RESUME","operator":"ops-1","evidence":"case-123","workspace":"example","upstream":"confirmed-task-id"}
```

- `RESUME` 仅在期限内确认原任务归属和工作空间后使用。只能补齐缺失的任务号，已有编号不可替换。超期请求会返回 409，退款仍会生效。请重新查询任务和槽位状态。
- `CLOSE` 仅在确认上游已结束或未受理、无需继续交付后使用。填写已绑定的 `upstream`，没有则传 null。关闭 UNKNOWN、释放槽位和冻结，成本继续待核对。若超期退款已完成，仅释放与原尝试绑定的隔离槽位。
- `BILL` 要求任务已结束且该次尝试已释放槽位。超时退款后若槽位仍隔离，确认零费用也会返回 409。等待查单确认结束或凭证核实后执行 `CLOSE`。在相同字段上增加 `billId`（唯一账单行或不计费凭证号）和 `actualCost`（人民币整数微元，14 分为 140000）。`NOT_SENT` 与 `RATE_LIMITED` 已自动按零费用结算。若历史账单在隔离期已确认，后续收到冲突凭证会标记 `LATE_CONFLICT` 并保留原账单，请人工复核。

成功或完全相同的重放返回 204，版本过期或证据冲突返回 409。操作记录保存在 `wan_review`。遇到 `LATE_CONFLICT`，核对迟到回执和已有结算，系统不会再次扣费、返还或改写终态。

### 创作异常与恢复

- 渠道停用、并发上限为 0 或尚未配置有效槽位时，新请求返回 404 `MODEL_UNAVAILABLE`。槽位临时占满时允许排队。排队默认上限为 300 秒，可通过 `ai.creation.queue-seconds` 调整。默认每 3 秒检查一批最多 16 条过期任务，转为 `FAILED` 并返还冻结点数。
- 本地生成完成后进入 `DELIVERING`，同事务释放槽位，在 `task_delivery` 暂存最多 4 MiB 的 PNG 及 SHA-256。启动脚本在已有数据卷上也会执行 `07-creation-v1a.sql`。交付失败后依次等待 2、4、8、16 秒再重试。连续 5 次失败则返还算力。成功或最终失败时删除暂存记录。
- 生成、交付及结算使用 90 秒租约。进程中断或结算回滚后，扫描器在租约到期后接管。已校验的图片只重试结算。若数据库持续异常，保留冻结和暂存记录，排查 Creation 日志与对应任务，避免手工重复发放。若上传已成功但回读持续失败，核对 MinIO 原路径上是否有未关联对象。
- `-Verify` 自动启动临时 MySQL 容器，在隔离库里执行关单竞态、支付锁等待和创作故障测试，并在退出时停止该容器。测试覆盖两次结算回滚、旧执行者写入、渠道降额、排队超时、交付重试和退款。网关联调还会核对任务、作品、流水、租约和槽位。

### V1b-1 到期关单与支付核对

建单时按 MySQL UTC 时钟固定 15 分钟付款窗口。订单和定时事件同事务写入。重新投递建单或到期事件不会延长窗口。启动脚本创建新 Topic 并执行 [订单升级脚本](../sql/ai/08-order-recovery.sql)，增加凭证、核对计划、索引和异常表。升级脚本会从本地 Pay 库回填金额、截止时间与终态一致的支付凭证，可重复执行。独立部署时须先完成数据库升级。

| 事件 | 业务动作 |
| --- | --- |
| `ai-order-expire`（DELAY） | Order 核对订单号、原始截止时间和当前时间。到期才从 PENDING_PAYMENT 进入 CLOSING |
| `ai-payment-close-requested` | Pay 按订单号锁定模拟支付记录并匹配金额和截止时间。已付款则按原支付号补发 `ai-payment-confirmed` |
| `ai-payment-closed` | 从未发起支付时保存支付号为空的关闭记录，阻止迟到支付。Order 校验回执后才能关闭 |
| `ai-order-closed` | Order 在关闭事务内写入最终事件。普通订单不涉及库存释放，后续由活动服务接入 |

Order 默认每 5 秒分别扫描最多 32 笔超期订单和 32 笔待核对订单。通过 `ai.order.expiry-scan-ms` 调整扫描间隔。到期后先给定时消息 10 秒处理时间，之后扫描兜底，付款截止时间保持不变。CLOSING 从首次关闭请求开始，依次间隔 1、2、4、8、16、30 分钟补查，有待发送或正在发送的请求时跳过。最后再等 30 分钟，仍无定论则停止自动补查，保留 CLOSING 并登记 CLOSE_UNRESOLVED。迟到的可信终态仍可生效。

Order 每 10 秒检查最多 32 笔到期的已付待履约订单，首次在支付确认 5 分钟后执行。通过内部接口 `GET /internal/grants/{orderNo}` 查询 Creation 发放流水。匹配用户、订单、点数和有效流水号后更新履约状态。仅在明确返回 204 时核对原已付事件。事件唯一且匹配、已到重试时间、状态为 FAILED 或 SENT 才复用原事件号重投。补偿最多 3 轮，累计投递达到 13 次后停止补偿。查询失败会延后 5 分钟再查，保留原事件和余额。

支付终态冲突、凭证或流水不匹配、核对耗尽时，查看 `ai_order_db.order_exception` 的 OPEN 记录，按订单号核对原始凭证与算力流水。核实解决后登记处理结果。异常记录保留供人工复查，迟到消息不会自动清除。Pay 库的 `payment_exception` 留给渠道侧异常。

以下查询仅供本地跨库排查。优先检查长期 CLOSING、金额或截止时间不一致、已支付但订单未更新的记录。再按订单号检查两库的 `outbox_event` 和 `consumed_event`。

```sql
SELECT o.order_no, o.status AS order_state, p.status AS pay_state,
       o.expire_at, p.payment_no, p.channel_trade_no, o.check_count, o.next_check_at
FROM ai_order_db.orders o LEFT JOIN ai_pay_db.payment p ON p.order_no=o.order_no
WHERE o.status='CLOSING'
   OR (o.status='PAID' AND o.fulfillment_status='PENDING')
   OR (o.status='PENDING_PAYMENT' AND o.expire_at<=UTC_TIMESTAMP(3))
   OR (p.status='PAID' AND o.status<>'PAID')
   OR p.amount_fen<>o.amount_fen OR p.expire_at<>o.expire_at;
```

当前仅启用模拟支付。若发现 PAYING、UNKNOWN 或 CLOSING，Pay 留在核对中并记录告警。没有明确的终态凭证时不关单、不发放。真实渠道查单、退款和人工处理接口仍需另行接入。

### 交易异常与恢复

- AI 业务接口收到 401 时重新登录。认证依赖不可用返回 503，未预期异常返回 500。遇到这两种错误保留登录态。
- 同一请求号并发购买时，若另一请求已受理，即使套餐随后调价或下架，同参数重试仍返回原购买号和原快照。更换参数继续返回 409。
- 待支付订单过期后只查询已有支付。Pay 用共享锁等候正在写入的支付记录，查询超时设为 2 秒。已确认时返回原支付号，仍在核对时返回当前状态。明确无支付记录、未发起或已关闭时返回 409。查询超时或不可用时返回 503，重试时沿用原订单号。关闭核对中（CLOSING）也只读取现有结果，不创建新支付。
- 交易消息格式错误时，消费者记录 `Rejected trade event` 并返回失败，不登记消费记录。数据库悲观锁冲突时，每次重新执行整个消费事务，含首次最多 3 次。仍失败则交由 RocketMQ 重投，超过 Broker 配置的次数后查对应消费组的死信。
- 到账回执连续投递失败 10 次后进入 `FAILED`。Creation 默认每 10 秒检查一批最多 32 条已到重试时间的失败回执，核对原流水、订单号和点数后复用原事件。保留投递次数和退避时间，最多再投递 3 次。达到上限后保留失败记录，查看 Creation 日志中的 `Outbox FAILED` 并人工核对。扫描不会改动余额。
- 原已付事件重放时可能在消费记录处去重，定时扫描无需依赖重放。使用新事件号重放相同业务时，若原到账回执记录缺失，按已有发放流水号补建。对仍在投递或已发送的回执不重复建单。

### V1b-2 多实例投递与死信恢复

每个服务实例独立扫描自己的 Outbox，默认每 2 秒唤醒一次，每批最多 8 条。正常停机时提前归还尚未开始发送的消息。在途发送中断时，其他实例可在 60 秒租约到期后接管。接管可能导致重复投递，消费组和业务流水分别去重。

发送失败或租约过期时，若累计已尝试 10 次，事件进入 FAILED。过期回收会把 `last_error` 设为 `LEASE_EXPIRED_OUTCOME_UNKNOWN`。此时 Broker 可能已收到消息，先核对消费记录和业务结果。已付和到账事件保留上文所述的有限补偿，过期回收给它们预留 5 分钟退避时间，人工补投前先核对自动补偿状态。

本地启动脚本自动运行 [09-outbox-replay.sql](../sql/ai/09-outbox-replay.sql)。[人工补投脚本](../scripts/ai/Replay-Outbox.ps1) 适用于本机 Compose 单 Broker、四个业务库共用同一 MySQL 的部署。脚本直接在本地核对生产库与消费库，操作人由执行者填写。跨集群部署需另行实现统一授权和审计。

先查原生产服务的 `outbox_event`，按业务编号核对订单、支付、发放流水和消费记录，确认故障原因已消除。以下 PowerShell 示例使用已付事件，替换事件号和订单号后执行预览。

```powershell
$event = @{ Topic='ai-order-paid'; EventId='<原事件 UUID>'; BizId='<订单号>' }
$view = ./scripts/ai/Replay-Outbox.ps1 @event
$view
```

- **投递失败**。仅允许无租约的 FAILED 行。若自动补偿已改回 PENDING，等待投递器处理。
- **消费死信**。原行须为 SENT。查看对应消费组的死信队列，例如 `%DLQ%creation-grant`。将该消息的队列编号和队列偏移量分别写入 `$event.QueueId`、`$event.Offset`，重新执行上面的预览命令。脚本读取指定死信并比对原消息体 SHA-256 摘要。原始记录缺失、死信过期、载荷不匹配或已有消费记录时停止补投并人工核对。

确认预览中的业务编号、事件号、状态及 `unconsumed` 后，执行单次补投。版本变化时先重新核对。记录真实操作人和故障修复依据。

```powershell
./scripts/ai/Replay-Outbox.ps1 @event -Version $view.version -Apply -Operator '<操作人>' -Reason '<核对结果与处理依据>'
```

命令成功表示原记录已重新排队。检查生产库 `outbox_replay`、`outbox_event`、消费库 `consumed_event` 和业务终态，确认实际完成。脚本保留原事件号、定时目标和发送次数，不删除 Broker 死信。相同租约版本和相同死信均只能登记一次。

`Start-V0.ps1 -Verify` 用专属 `ai-v1b-probe` 主题和 `ai-v1b-check` 消费组测试死信，不改变业务消费组重试策略。两个消费者对带 `dlqProbe` 标记的消息采用同一规则。两个并发探针各自使用唯一业务编号查询 Broker 索引，按事件号和消息体摘要核对，再分别检查重放审计与消费记录。测试须能从命令行调用 `pwsh` 和 Docker Compose。隔离 MySQL 测试使用两个投递器和模拟发送故障，交易测试用不同事件号重放同一订单 100 次并检查发放流水。

## 验证范围

- [购买测试](../scripts/ai/Test-Trade.ps1) 使用两个临时登录用户，验证版本类型、并发购买、重复付款和跨用户隔离。测试先核对 15 分钟原始投递时间，再为单笔订单设置 6 秒测试定时消息。另一笔模拟已付订单暂扣首次支付确认，验证到期扫描能恢复到账且迟到确认不重复发放。退出时移除测试登录记录与对应会话，保留测试订单、账户、流水和消息记录供复核。
- 回执补偿测试仅在本机 Compose 库执行。脚本创建临时触发器 `ai_creation_db.test_hold_receipt_<订单号>`，将指定测试订单的首条回执置为失败 10 次后的状态。先验证余额已增加、订单仍待履约，再在 `finally` 中删除触发器并让回执到期。补发后应只有一笔发放流水和一次订单消费，原回执投递次数变为 11。若进程被强制终止，可用 `SHOW TRIGGERS FROM ai_creation_db` 核对并清理本次测试遗留的触发器。
- [登录测试](../scripts/ai/Test-Login.ps1) 在独立测试库写入临时用户和渠道。验证两种报文都返回精确的字符串用户编号和令牌，并检查错误密钥、双字段、缺签、渠道不一致、跳过验签、非 JSON 和内容篡改会被拒绝。结束后清理测试数据库行。
- [约束测试](../scripts/ai/Test-Schema.ps1) 在事务中检验普通订单空预占号、未支付关闭记录、重复资格、负库存、余额守恒、重复发放、隔离槽位和支付渠道。成功样例回滚，预期失败校验 MySQL 错误码。
- [集成测试](../lingcanvas-ai/lingcanvas-ai-campaign-service/src/test/java/com/lingcanvas/ai/campaign/InfrastructureTest.java) 检查事务回滚、消费异常后重试、重复消费、普通消息、未来定时消息和过期定时消息。测试用 `ai-v0-probe` 与 `ai-v0-delay`，在活动库保留测试投递记录与消费记录。普通 Maven 构建跳过外部集成用例，`-Verify` 会显式启用它们。
- `-Verify` 还使用本机 MySQL 验证购买重试遇到调价或下架、查单等待支付提交及超时、不同用户并发写入相邻订单的发放流水。交易消息格式和锁冲突重试由单元测试覆盖。

- `Test-Trade.ps1` 验证到账后并发提交同一任务、重复结算保护、私有下载、跨用户隔离和 MinIO 匿名访问限制，保留测试图片和任务记录。另有 MySQL 集成用例验证 10 点余额下提交 100 个不同任务、重复取消和模拟上传失败。
- 收发测试还检查两个相邻的 18 位业务编号经过 Outbox 和 RocketMQ 后仍是不同的字符串。后续业务 DTO 和事件载荷中的 ID 也应显式使用字符串，金额和算力仍用整数。
- HTTP 健康检查能验证应用启动与数据库连接。RocketMQ 的实际可用性由收发测试单独验证。若连接报错，先查看 Broker 注册状态与 Proxy 路由，再检查测试 Topic 的消息类型。

当前环境仅供本机开发。失联后自动重新渲染仅适用于本地演示渠道，真实付费渠道仍需先按上游任务号核对调用结果。
