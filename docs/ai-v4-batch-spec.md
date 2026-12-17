# V4 · 模板、批量创作与历史复用

[规格总纲](ai-expansion-spec.md) · 下一版 [社区与消息](ai-v5-community-spec.md) · 拟开发

**发布目标**　用户输入一次商品描述，生成多种风格的图片，在同一页选图、核对费用并再次创作。以现有 768 × 768 单图能力为边界。先交付本地演示，再以受限账号独立验收万相。所有真实调用须计入试用和成本预算。

## 1. 页面与操作

| 路由 | 交互与状态 |
| --- | --- |
| `/` 与 `/templates` | 公开展示模板封面、用途、示例、可选风格和结果来源。访客可以填表，登录后再查个人报价。演示图和真实模型样例分别标识 |
| `/create?templateId=…` | 保留原单图模式。模板模式按定义渲染字段，右侧按选择顺序预览最终提示词、每张费用及总费用，移动端汇总置于提交按钮上方 |
| `/batches/:batchId` | 显示总数、各状态数量、总冻结初值、仍冻结、已消费、已返还。每项有序号、风格、状态、失败说明和可用操作。最多选两张成功图并排对比，窄屏上下排列 |
| `/library` | 新增“批次”与独立分页作品列表，保留最近任务。按创建时间倒序，点击图片进入原作品详情。切换设备后可定位批次 |
| `/works/:assetId` | 作者查看当次提示词、尺寸、模型和来源任务。点击“使用这组参数”进入可编辑草稿，原作品保持不变。参数相同也不保证生成相同图像 |

**操作约束**

1. 先提供“商品场景”和“灵感插画”两个内置模板。商品字段为主体 `subject`、材质 `material`、背景 `background`，插画字段为主体、环境 `scene`、氛围 `mood`。主体必填 1–80 字，其余可选至多 120 字。风格为服务端枚举，至少提供三种不同描述。
2. 每个风格生成一张，允许 1–6 个不同风格，重复值直接报错。可选值受模板和渠道上限约束。示例商品采用“自然侧光”“纯色极简”“暖调木桌”。服务端仅替换允许的占位符，忽略空片段，拒绝未定义字段和表达式，不执行模板代码。
3. 规范化时去首尾空白、统一换行，风格保留提交顺序。按 Java UTF-16 长度校验最终描述，演示模型最多 2000，万相最多 500。万相首轮上限 2 张且受现有账号限制。返回字段级错误并保留输入，不自动截断。
4. 用户确认时明确显示“最多冻结 N 点，按成功张数结算”。余额不足时带草稿返回地址跳转算力中心，回来重新预览。报价改变或模板更新必须再次确认。禁止从购买完成页自动触发生成。
5. 取消只影响尚在排队的项。运行中和核对中的项保留状态。失败项“重新生成”创建新的有价任务，必须确认最新报价。网络异常的“核对提交”只沿用原请求号和原参数。
6. 正常模式按 2、3、5 秒退避查询批次，隐藏标签页停止轮询，恢复可见立即查一次。所有子项终态时停止。用户离开页面不会取消任务。

## 2. API 合同

沿用[共用约定](ai-expansion-spec.md)。路径均以 `/api` 开头，除模板列表外需登录。价格以服务端快照为准。返回结构中的省略内容见下方案例。

| 方法与路径 | 输入 | 成功结果 |
| --- | --- | --- |
| `GET /templates` 公开 | 可选 `appId` | 200，`{items:[{templateId,version,title,cover,fields,styles,example,modelIds}]}`。fields 给出 key、label、required、maxLength，公开 modelIds 只含可演示模型（当前 301） |
| `GET /templates/{templateId}/models` | 登录，查询参数 `templateVersion` 为当前模板版本 | 200，`{items:[{modelId,mode,maxBatchSize,maxPromptLength}]}`。按模板、账号资格和已启用渠道取交集。302 仅对已授权且有剩余额度的试用者可见。资格变化后重查，不替用户改模型 |
| `POST /batches/preview` | 下方创建体去掉 pricingVersion 和 previewHash | 200，模板版本、报价、规范化条目和摘要。无扣点、无调用、无保留名额 |
| `POST /batches` | 下方创建体和幂等头 | 202，`{requestId,batchId,totalCredits,items:[{index,taskId}]}`。重复请求返回相同映射 |
| `GET /batches/by-request/{requestId}` | 本人请求号 | 200，受理结果。暂未找到为 404，不能由此判断并发请求已失败 |
| `GET /batches` | cursor、limit | 200，批次摘要，按 `createdAt,batchId` 倒序 |
| `GET /batches/{batchId}` | 本人批次 | 200，摘要及条目，见下方样例 |
| `POST /batches/{batchId}/cancel` | 空体 | 200，当前批次详情。重复调用无额外流水 |
| `GET /assets` | cursor、limit | 200，本人作品 `{assetId,taskId,batchId?,createdAt,mediaType}`，按 `createdAt,assetId` 倒序，与最近任务数量无关 |
| `GET /tasks/{taskId}/recipe` | 本人任务 | 200，`{modelId,prompt,width,height,templateId?,templateVersion?,style?,sourceTaskId?}`。只读允许字段，永不返回整个 params |
| `GET /batches/{batchId}/archive` | 本人已结束批次 | 200，ZIP 流包含成功 PNG 和逐项状态清单。未结束或无成功项返回 409 |

示例以本地演示模型为准。摘要和 ID 仅作字段示意。

```json
{
  "templateId": "1001",
  "templateVersion": 1,
  "modelId": "301",
  "fields": {"subject":"白瓷杯","material":"陶瓷","background":"浅灰墙面"},
  "styles": ["daylight","minimal","warm"],
  "pricingVersion": 1,
  "previewHash": "服务端预览返回的64位十六进制摘要"
}
```

`preview` 返回 `{templateVersion,pricingVersion,unitCredits,totalCredits,width,height,items:[{index,style,prompt}],previewHash}`。摘要覆盖模板版本、模型、单价与版本、尺寸及全部有序渲染结果。服务端按相同规则重算。新建时若有可选 `sourceTaskId`，预览与创建均传入并校验归属，纳入摘要。

```json
{
  "batchId":"8100","createdAt":"2026-12-16T08:00:00Z","status":"PARTIAL",
  "total":3,"succeeded":2,"failed":1,"cancelled":0,"pending":0,
  "totalCredits":30,"frozenCredits":0,"consumedCredits":20,"releasedCredits":10,
  "items":[
    {"index":0,"taskId":"8101","style":"daylight","status":"SUCCEEDED","costCredits":10,"assetId":"9101"},
    {"index":1,"taskId":"8102","style":"minimal","status":"FAILED","costCredits":10,"reason":"DELIVERY_FAILED"},
    {"index":2,"taskId":"8103","style":"warm","status":"SUCCEEDED","costCredits":10,"assetId":"9103"}
  ]
}
```

**再次创作**　单项失败重试和自由编辑都先调用 recipe，使用现有 `GET /models/{modelId}/quote` 和 `POST /tasks`。扩展单图提交可选 `sourceTaskId`，非空时验证本人归属并单独存储，参与请求摘要。缺省时保持旧摘要算法和响应。旧模板停用后允许复用本人纯文本参数，模型停用则先选择可用模型。

**下载与资源占用**

- 沿用 [task_delivery](../sql/ai/07-creation-v1a.sql) 的 PNG 上限 4 MiB。每批最多 6 张，原始图片合计至多 24 MiB，ZIP 目录和清单单独计算。按本人批次、资产归属、对象元数据预检数量和长度，超限在发送响应前返回 413。文件名使用 `01.png` 等固定序号。
- 每账号同时下载 1 个 ZIP，每实例最多 2 个，繁忙返回 429。释放查询连接后逐张读取，每张验证实际字节数、摘要后写入 ZIP。不得在堆内拼装整个压缩包。中途错误中断传输并记录 traceId，成功、失败和客户端断开均释放并发名额。存储故障不改变已交付状态。
- 前端使用 [requestBlob](../lingcanvas-web/src/api/http.ts) 传 `{auth:true,signal}`，取得完整 Blob 后创建临时对象 URL 下载并释放。账号切换取消下载，401 提示重新登录，429 按 Retry-After 重试。下载失败只重试下载，不再次生成。

## 3. 表结构与事务

在 `ai_creation_db` 增加 `19-creation-batches.sql`。ID 为 BIGINT，时间 DATETIME(3)，请求号按二进制区分大小写。

| 表 | 必要字段与约束 |
| --- | --- |
| `creation_template` | `template_id,version` 联合主键，app_id、title、schema_json、renderer_key、styles_json、model_ids、cover、status。已使用版本不可变，另以 `template_head(template_id PK,current_version)` 指向当前版本 |
| `creation_batch` | batch_id PK、user_id、request_id、payload_hash BINARY(32)、template_id、template_version、model_id、pricing_version、fields_json、item_count、total_credits、created_at。唯一 `(user_id,request_id)`，索引 `(user_id,created_at,batch_id)` |
| `creation_batch_item` | `(batch_id,item_index)` 主键，task_id 唯一、style_key。序号从 0 连续递增。状态及费用读取 creation_task，不建第二份结算记录 |
| `creation_task` | 新增可空 source_task_id、failure_code VARCHAR(48)，索引 `(user_id,source_task_id)`。积压统计复用[调度索引 ix_dispatch_user](../sql/ai/15-creation-dispatch-admission.sql) 的 user_id、status 前缀。单图老记录为空。已有 params 保存本次调用参数，内部 workspace 不进入任何复用响应 |
| `creation_admission` | user_id PK，作为同一账号单图与批量受理的串行入口。按需幂等插入，不存派生余额或任务计数 |
| `live_user_slot` | 主键 `(user_id,slot_no)`，attempt_id 可空且唯一。真实渠道领取时原子占用，释放时校验 attempt_id，隔离中的尝试仍占名额 |

**受理事务**　从 [CreationTaskController](../lingcanvas-ai/lingcanvas-ai-creation-service/src/main/java/com/lingcanvas/ai/creation/CreationTaskController.java) 提取公共受理逻辑。单图与批量共用一个服务层方法，批量禁止循环请求 HTTP。

1. 校验结构，按规范化输入计算 payload_hash，先查询本人已受理记录。命中后按原结果重放，即使此时价格已变、模板下线或新建开关已关闭。
2. 受理使用 READ COMMITTED 短事务。对本人 creation_admission 行加排他锁，先复查幂等记录，再校验积压。单图、批量和再次创作共用入口。按下表从已提交任务统计，其他提交必须取得同一账号锁。取消和交付只会降低积压，不反向获取受理锁。锁定模板和报价版本，重算预览。用带溢出检查的乘法计算总点数和渠道预估费用。
3. 真实试用按 `wan_trial → credit_account` 顺序更新。一次条件更新预留 N 次，须同时满足 `accepted + N ≤ maxTasks` 与 `estimated_fen + N × 单张预估分 ≤ budgetFen`。任一超限返回 TRIAL_LIMIT。本地模型跳过试用行。扩展 [TaskCredits](../lingcanvas-ai/lingcanvas-ai-creation-service/src/main/java/com/lingcanvas/ai/creation/TaskCredits.java)，以 `available ≥ 总价` 为条件，一次将总价从可用转为冻结，未命中返回 INSUFFICIENT_CREDITS。单图同样按 N=1 处理。
4. 仅批量入口插入批次并分配 N 个 taskId，原单图入口仍只写一项并使用原请求号。每个子任务写原单图参数、关联和本地公平调度到达位置，使用内部请求号 `batch:{batchId}:{index}`，冒号不在外部请求号允许字符中。逐任务写入一条 TASK/FREEZE 流水和一条 READY Outbox 事件，流水合计等于账户本次冻结增量，禁止再调用单图冻结方法重复扣账。任一写入失败全部回滚，包括试用次数和费用。
5. 并发唯一键冲突后退出失败事务再查原批次并比对摘要。相同请求只产生一次账户冻结、N 条冻结流水和 N 个就绪事件。外部模型、对象存储和网络投递在提交后执行。
6. 领取时仍由 [TaskQueue](../lingcanvas-ai/lingcanvas-ai-creation-service/src/main/java/com/lingcanvas/ai/creation/TaskQueue.java) 管理槽位与预算。试用累计受理限额和执行日预算分开计算。预览不保证执行日有余量，超时或明确失败沿用原结算和补偿。
7. 批量取消按任务 ID 升序逐项执行现有条件更新和解冻，每项独立事务，允许中断后再次取消。领取先成功时不得强行取消。取消不会倒扣已消耗的试用受理次数。

**受理与执行上限**　以下为可配置初值。幂等重放不占新名额。

| 维度 | 初值 | 判定时点 |
| --- | ---: | --- |
| 单批张数 | 演示 6，万相 2 | 预览和提交都检查，超过可用风格数或渠道限制返回 400 |
| 每人未完成批次 | 3 | 新建批次时统计含非终态子项的不同批次，第四批返回 `429 BATCH_BACKLOG_LIMIT` |
| 每人未完成图片 | 18 | 单图和批量合计，含核对中。当前数加 N 超限返回 `429 TASK_BACKLOG_LIMIT` |
| 每人真实调用并发 | 2 | 领取时与渠道槽位在同一事务占用，取个人、渠道和预算允许值的交集。无空位则暂缓，不推进公平位置。已授权且结果不明时保留占用，确认结束后释放 |

积压拒绝附当前数、上限与 Retry-After，不产生任务、冻结、试用预留或事件。上线个人槽位前暂停新领取，先按在途和隔离尝试回填占用。历史占用超过上限时等待自然回落，不强行释放。

## 4. 进度、失败与恢复

一次一致性查询读取子任务及交付资产。状态按下表自上而下匹配，禁止依赖前端累加消息。

| 条件 | 批次状态 |
| --- | --- |
| 全部 QUEUED | QUEUED |
| 任一 UNKNOWN | VERIFYING |
| 仍有 QUEUED、SUBMITTING、RUNNING 或 DELIVERING | RUNNING |
| 全部成功 | SUCCEEDED |
| 全部取消 | CANCELLED |
| 已结束且至少成功一张 | PARTIAL |
| 其余终态组合，包括失败与取消混合 | FAILED |

- `pending = total − succeeded − failed − cancelled`，核对中计入 pending。总价恒等于仍冻结、已消费与已释放之和。每个终态任务恰有一条 CONSUME 或 RELEASE。账户保持 `granted = available + frozen + consumed`。
- **失败原因**　所有进入 FAILED 的条件更新同事务写入 failure_code。排队超时为 QUEUE_TIMEOUT，上游明确拒绝受理为 PROVIDER_REJECTED，上游受理后失败或取消分别为 PROVIDER_FAILED、PROVIDER_CANCELLED，本地生成失败为 GENERATION_FAILED，交付最终失败为 DELIVERY_FAILED，核对到期返还为 VERIFICATION_TIMEOUT。批次 reason 与 V6 publicFailureCode 读取相同白名单值。无法分类和历史空值使用 UNKNOWN_FAILURE。未决、取消和成功项不伪造失败原因，迟到反馈不得改写已结算原因。
- 409 分类处理。`PRICE_CHANGED` 附新报价，`TEMPLATE_CHANGED` 或 `PREVIEW_CHANGED` 要求重新预览，`INSUFFICIENT_CREDITS` 引导补足余额，`TRIAL_LIMIT` 提示切回演示模式，`IDEMPOTENCY_CONFLICT` 禁止自动重发。模型不可用返回 404，字段非法返回 400 并指出 itemIndex 和 field。
- 提交前按账号将请求号、输入快照和时间写入当前标签页 sessionStorage，成功或明确拒绝后清除。刷新先按请求号查询，未确认时允许用户按原键重发。切换账号或退出后清除快照。无法使用浏览器存储时保留内存态并提示通过批次历史核对。
- 上游结果不明时只查原尝试。沿用原超时返还与迟到回执隔离。已返还后查到上游成功只核对成本与槽位，不能重新扣点。自动重投须有明确未受理证据。

## 5. 实施与验收

| 阶段 | 交付条件 |
| --- | --- |
| V4.0 基础 | 网关与服务端错误体、traceId、失败字段、执行器隔离、4 MiB 边界、旧接口回归 |
| V4.1 模板 | 公共和个人模型列表、模板渲染、报价摘要和切换账号验证 |
| V4.2 受理 | 统一锁顺序、积压限制、总额冻结、逐图结算、重放与回滚 |
| V4.3 交付 | 取消、再创作、私有下载、公平调度和并发验证 |

`AI_BATCH_ENABLED` 关闭时只拒绝新批次，查询、取消和历史下载可用。新增 `CreationBatchTest`、前端 `batch.spec.ts` 和脚本 `Test-Batch.ps1`。异常通过隔离桩制造。

| 编号 | 场景与通过条件 |
| --- | --- |
| V4-01 | 账户 100 点，三张单价 10。受理后可用 70、冻结 30。两成功一失败后可用 80、冻结 0、消费 20，ZIP 有两张图和三条清单 |
| V4-02 | 本地三张共 30 点，可用仅 20 点。返回 INSUFFICIENT_CREDITS，批次、子项、冻结与就绪事件增量均为零 |
| V4-03 | 20 路同键同体并发和一次响应丢失，只生成一个批次。调价后重放仍返回原批次，同键变更风格返回 409 |
| V4-04 | 领取与取消并发、重复取消、工作进程重启，已领取任务继续，取消项只解冻一次，完成后无遗留冻结 |
| V4-05 | 一项结果未知时显示核对中，禁止自动重绘。超时释放后迟到成功不二次收费，成本仍可查 |
| V4-06 | 创建超过 50 个任务，旧作品仍可分页定位。另一账号查询批次、复用参数、下载 ZIP 均为 404 |
| V4-07 | 预览后调价或换模板版本，原提交零写入。刷新核对、切换账号、移动端对比和旧单图请求重放均通过 |
| V4-08 | 单独记录受限渠道成功交付、成本与试用消耗。无授权或额度则标为未验收，对外仅开放演示模型 |
| V4-09 | 万相两张，试用只剩一次或预算仅够一张。返回 TRIAL_LIMIT。另在试用预留后模拟账户不足及第二条事件写失败，全部回滚。使用隔离桩 |
| V4-10 | 演示模板配六种风格，A、B、C 等权。A 提交 6 张，首项领取后 B、C 各提交 1 张。单槽位、两工作实例竞争，B、C 均在 A 六张全部领完前获调度。失败领取不推进时钟，最终 8 项各结算一次。记录领取顺序供 V7 回放 |
| V4-11 | 暂停领取，三批各 2 张后第四批被拒。另测已有 17 张并发提交两张单图，最多再受理一张。满额重放已受理请求成功，取消释放名额。真实槽位隔离时不能超配 |
| V4-12 | 访客和未授权用户看不到 302。新接口 401、400、409、429 均能关联响应头和日志，旧单图调价响应兼容。带身份头下载成功，4 MiB 可打包，超 1 字节预检拒绝。慢下载断开后释放名额 |
