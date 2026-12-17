# V5 · 灵感社区、同款与消息

[规格总纲](ai-expansion-spec.md) · 依赖 [V4](ai-v4-batch-spec.md) · 下一版 [运营与路由](ai-v6-operations-spec.md) · 拟开发

**发布目标**　创作者可选择只分享链接、参加广场展示或授权同款。访客能发现作品，登录后可收藏并创建自己的任务。作者能撤回，系统能通知审核和创作结果。

## 1. 可见性与审核

| 作品状态 | 原分享链接 | 社区列表、详情、缩略图 | 同款参数 |
| --- | --- | --- | --- |
| 私有、审核中、驳回、撤回或运营下架 | 不可读 | 不可读 | 不可读 |
| 已审核且已发布，仅链接 | 有效 | 不可读 | 不可读 |
| 已发布且选择展示，社区审核通过 | 有效 | 可读 | 另看同款授权 |
| 展示可读且授权同款、参数审核通过 | 有效 | 可读 | 登录后可读 |

1. 保留[原分享和收藏](ai-v0-runbook.md)语义。历史分享不自动曝光。作者在作品详情打开“加入广场”，另选“允许他人查看提示词并做同款”。提交前完整预览将公开的内容，默认均关闭。
2. 原图片审核与社区文案审核分开。公开原图已审核才可创建社区申请。标题 1–40 字，分类为插画或商品，标签从官方词表选 0–3 个。首版展示系统化名，不展示手机号、登录名或用户 ID。开启同款时由服务端抽取最终提示词、公开模型标识、宽高，交给审核员一同审查。
3. 新申请进入 PENDING。审核通过后上架，驳回后作者可看公开原因、修改再提交。内部备注仅审核员可见。修改标题、标签或开启同款生成新修订，旧修订立即隐藏。关闭同款即时生效，无需等待审核。关闭广场保留链接分享。
4. 修改现有 `AssetController.withdraw`，作者撤回原分享时锁定 asset 再锁 community_post，在同一事务中递增分享和帖子版本、清空令牌、下架帖子、关闭同款并使待审修订失效。无帖子时仍可撤回。事务提交后再清理缓存，清理失败时公共读也必须即时失效。原收藏按现有逻辑隐藏，再次发布时可恢复收藏，但必须重新选择社区展示。运营下架违规原图同时禁止再次发布，须经人工复核解除。只下架帖子不影响独立链接。
5. 已经合法下载的文件和已读出的文字不能远程收回。界面在授权前明确提示。撤回后不再提供新读取，已创建的他人私有任务独立执行，不显示失效来源链接。

## 2. 页面与 API

`/explore` 支持最新、热门、分类、标签和加载更多。缩略图带原始宽高，首屏外懒加载。`/explore/:postId` 展示标题、作者化名、分类、标签、收藏、点赞、做同款和原分享入口。`/messages` 为登录用户的消息列表。原 `/favorites`、`/s/:token` 继续可用。

下表路径以 `/api` 为前缀。新增写操作按[总纲](ai-expansion-spec.md)执行。审核端的角色、日志和版本控制见 V6，V5 在内部审核接口先实现相同业务服务。

| 方法与路径 | 输入 | 响应与规则 |
| --- | --- | --- |
| `GET /community/posts` 公开 | sort=new/hot、category、tag、cursor、limit | 200 分页，卡片为 `{postId,title,alias,category,tags,thumbUrl,width,height,likeCount,canRemix,publishedAt,revision}` |
| `GET /community/posts/{id}` 公开 | 当前帖子 | 200，卡片加 sharePath。禁止在匿名响应带提示词 |
| `GET /community/posts/{id}/thumb` 公开 | 当前帖子及 revision | 200 图片，授权失效统一 404。摘要不符返回 503 |
| `GET /assets/{id}/post` | 作者 | 200，当前授权、审核状态、公开原因、revision 和 shareVersion，未建帖返回空配置 |
| `PUT /assets/{id}/post` | 作者传下方配置 | 200，未建帖传 revision=0，首建成功返回 revision=1。原始版本及内容完全相同的首建请求可重放。旧版本的修改返回 409。撤展时只需两个版本号和 listed=false |
| `GET /community/posts/{id}/me` | 登录 | 200，`{liked,favorited}`。收藏写操作复用现有分享令牌接口 |
| `PUT /community/posts/{id}/like`、`DELETE /community/posts/{id}/like` | 登录，空体 | 200，`{liked,likeCount}`。同一账号连续同方向操作只改变一次 |
| `GET /community/posts/{id}/recipe` | 登录，带 revision | 200，`{postId,revision,prompt,modelId,width,height}`。无授权 404，版本变更 409 |
| `GET /messages` | cursor、limit、unreadOnly | 200，分页及 unreadCount，条目有 messageId、kind、title、target、createdAt、readAt |
| `PUT /messages/{id}/read` | 本人 | 200，返回 readAt 与 unreadCount。重复已读保留首次时间 |
| `GET /messages/stream` | 登录，可传 Last-Event-ID | 200，SSE 返回变更提示，列表是最终依据 |

**V5 内部审核**　上线运营页面前，由受信任的内部调用方沿用图片审核的双重凭据，未配置凭据时拒绝访问。新增 `GET /internal/post-reviews` 按提交时间和 postId 升序返回待审修订，`GET /internal/post-reviews/{postId}` 返回该修订的文案、授权范围和预览，`POST /internal/post-reviews/{postId}/decision` 接收 revision、outcome（APPROVED 或 REJECTED）、reviewer、publicReason、privateNote。服务端锁定作品和帖子后检查当前分享与修订。仅对 PENDING 写入结论，更新状态和修订号，保存审核记录并发送作者消息。返回 200 和最新状态，旧版本返回 409。V6 将管理端 APPROVE、REJECT 映射到相同处理方法。V6 的运营封禁表随该版本启用，V5 通过帖子状态和原图撤回控制曝光。

作者提交配置示例

```json
{
  "shareVersion": 3,
  "revision": 0,
  "listed": true,
  "allowRemix": true,
  "title": "窗边的白瓷杯",
  "category": "PRODUCT",
  "tags": ["minimal","daylight"]
}
```

**做同款**　点击时先验证登录，再读取当前授权和修订。前端只把白名单参数放入本账号的内存草稿，跳转 `/create`。提醒用户检查提示词，重新查本人报价和模型资格。模型不可用时引导手动选择，禁止自动切到付费模型。点击同款本身不扣点。来源可选 `sourcePostId,sourceRevision`，与 V4 的私人 sourceTaskId 互斥。提交时再次验证来源，授权失效返回 `409 SOURCE_UNAVAILABLE`，提示移除关联或退出。绝不向访客返回他人 taskId、原始 params、工作空间、资产路径或账务字段。

## 3. 数据结构与读取路径

新增 `20-community.sql`，在创作库实现。每次修改先按主键锁 asset，再锁 post，之后处理审核历史和互动。与原 [AssetController](../lingcanvas-ai/lingcanvas-ai-creation-service/src/main/java/com/lingcanvas/ai/creation/AssetController.java) 的撤回、收藏锁顺序一致。

| 表 | 字段、唯一约束与索引 |
| --- | --- |
| `community_post` | post_id PK、asset_id 唯一、author_id、revision、share_version、title、category、alias、status、allow_remix、recipe_json 可空、submitted_at、published_at、updated_at。状态 PENDING / LIVE / REJECTED / HIDDEN / BLOCKED，索引 `(status,category,published_at,post_id)` 及无分类版本，审核索引 `(status,submitted_at,post_id)` |
| `post_tag`、`post_like` | 标签主键 `(post_id,tag)`，反向索引 `(tag,post_id)`。点赞主键 `(post_id,user_id)`，含 created_at 与时间索引。收藏继续使用 asset_favorite |
| `post_review` | `(post_id,revision)` 唯一，保存审核快照摘要、decision、reviewer_id、public_reason、private_note、reviewed_at。旧审批不能覆盖新修订 |
| `asset_thumbnail` | asset_id PK、digest、object_key、status、attempts、next_run_at、lease_until。私有对象，不写公开 URL |
| `user_message` | message_id PK、user_id、kind、biz_key、target_json、created_at、read_at。唯一 `(user_id,kind,biz_key)`，索引 `(user_id,created_at,message_id)` 和 `(user_id,read_at)` |
| `creation_task` | 可选 source_post_id、source_revision，必须同时有值或都为空，不能与私人来源并存 |

**公共读条件**　从主库校验 `post.status=LIVE`、`asset.visibility=PUBLIC`、`audit_status=APPROVED`、令牌存在、分享版本与帖子绑定一致且未被封禁。只允许在此基础上读同款。封面、榜单和缓存命中后同样执行。读取对象完成后再次校验令牌和修订。失效返回 404，禁止向对象存储签发长期直链。公共图片首版用 `Cache-Control: private, no-store`。未撤回时分享原图接口继续按原约定访问。

**缩略图**　创建申请时登记缩略图任务，后台每次领取一条，租约 60 秒。最长边 480 px，保持比例，转 JPEG 并去除元数据。仅解码本服务生成且已校验的 PNG。失败按 1、5、30 分钟重试，仍失败标记待处理。审核通过但缩略图未就绪时暂不进入列表，作者页显示处理中。生成不计用户点数。

**Redis 接入**　在 [Creation POM](../lingcanvas-ai/lingcanvas-ai-creation-service/pom.xml) 引入 Spring Data Redis，按[部署配置](../deploy/ai/compose.yaml)接入普通 `redis`，保留 `campaign-redis` 专用于活动。榜单键为 `lc:{env}:community:rank:likes:{snapshotId}`，另设 current 指针。先完整写入带过期时间的快照再切换指针。初始连接超时 500 ms，命令超时 200 ms。`AI_COMMUNITY_RANK_ENABLED=false` 时跳过 Redis 榜单读写，最新列表仍可用。只缓存候选 ID、排序值和版本，不缓存授权结论。

**榜单**　最新列表以 `published_at,post_id` 倒序。热门每 30 秒按当前点赞总数重算，分数与卡片上的点赞数使用相同口径。只取已上架候选，按分数、上架时间、ID 倒序保存前 500 个至 Redis，按分类标签从候选过滤。快照保留 15 分钟，游标带快照号与排名。翻页过滤下架项后向后补齐，快照失效返回 `409 RANK_EXPIRED` 并回到第一页。Redis 不可用时明确切到最新并重置游标。点赞数实时按关系表汇总，热榜按快照刷新。

**聚合与索引**　按 post_id 汇总 post_like 的有效记录，主键保证每个账号对每个作品最多计一票。收藏独立保存。运行 `26-community-likes.sql` 新增用户维度索引和图库点赞表。个人空间通过 `GET /api/community/likes` 分页查看仍公开的已赞作品，列表通过 `GET /api/community/liked-ids?ids=...` 一次查询最多 50 条作品的个人点赞状态。

**图库**　公开计数通过 `GET /api/community/references` 获取，登录后使用 `GET /api/community/references/me` 同时获取当前账号的点赞状态。账号通过 `PUT/DELETE /api/community/references/{referenceId}/like` 点赞和取消。新增素材时需要同步维护前端图库和服务端允许的编号。图库与社区分别排名。游客对图库的点赞保存在本机，不上传或合并到账号。旧的 `/favorites` 重定向到 `/space?tab=favorites`。

**执行隔离**　缩略图使用独立有界执行器，首轮两线程、等待队列 8 项。只领取可执行数量，满载时保留待处理状态，禁止调度线程代做。榜单每次只允许一个实例重算，领取定时租约后执行，失败保留未过期快照。通知、榜单和缩略图事务结束后再交给外部 I/O。

## 4. 消息与故障恢复

- 第一批消息为单图终态、批次完成、算力到账、图片或帖子审核结果。批次内不逐张打扰。业务键分别为 taskId、batchId、orderNo、对象 ID 加审核版本。消息标题采用固定文案，target 只含类型和本人的资源 ID。
- 在同库单图结算、发放及审核事务内写入去重消息。批次结算时同事务登记 `batch_notice_pending(batch_id PK,next_check_at)`，扫描器每 5 秒抽取至多 50 个已到期批次。若有未结束项，推迟复查。全终态则插入唯一消息并删除待查行。扫描独立事务，不在持锁时推 SSE。
- 沿用 code/token 请求头，使用 fetch 流读取 SSE，凭据不进入 URL。连接建立先同步未读数，随后每 5 秒批量查活跃用户的消息变更，20 秒发送心跳，每 5 分钟重连并复核登录。事件如 `id: 9123`、`event: inbox`、`data: {"messageId":"9123"}`，以空行结束。
- SSE 仅提示刷新。断线按 2、5、15 秒退避，三次失败转 30 秒轮询。重连、页面恢复和事件到达都拉取第一页与未读数，不能仅以最后一个 ID 推断已读。切换账号立即取消连接。网关关闭该路由响应缓冲。连接配额由 Creation 统一控制，超限返回 429。
- **请求限频**　在网关 AI 分支对公共列表按可信来源 IP 限制每分钟 120 次，对已认证账号限制每分钟 5 次申请和 60 次互动。使用普通 Redis 的 `lc:{env}:rate:{scope}:{subject}:{minute}` 原子递增并设置过期，按动作区分计数，超限返回 429 和 Retry-After。原有路由总量限制继续生效。限频组件单独故障时，公共读取按实例保守限频，申请和互动返回 503。撤回不参与活动限频，身份验证仍须通过。
- **连接上限**　Creation 在发送 SSE 响应头前按 userId 和 connectionId 原子申请 Redis 租约，键为 `lc:{env}:inbox:sse:{userId}`，按到期时间清理后最多保留两条。租期 60 秒，每 20 秒按原连接续租，断开只删除自己的连接。申请不可用返回 503，续租失败关闭流并退回列表轮询。共享登录依赖不可用时不得降级为匿名读取私有消息。

## 5. 发布与验收

先实现授权与撤回测试，再做广场、互动和消息。`AI_COMMUNITY_ENABLED` 关闭后停止公共帖子读取、申请和互动，保留作者撤展、原分享和原收藏。`AI_INBOX_STREAM_ENABLED` 关闭时保留列表与轮询。测试建议放入 `CommunityVisibilityTest`、`InboxTest` 与 `community.spec.ts`。

| 编号 | 场景与通过条件 |
| --- | --- |
| V5-01 | 旧公开链接可用，但广场、榜单、同款均不可发现。单独关闭同款不影响展示 |
| V5-02 | 撤回与缩略图读取并发，撤回事务提交后复核失败。旧令牌、旧图、帖子与同款均不可读，收藏隐藏。重发后旧令牌仍失效 |
| V5-03 | 同时审批和修改文案，只有当前修订能上架。被驳回的作者可读公开原因，读不到内部备注 |
| V5-04 | 50 次并发点赞只增加一条关系，重复取消为零。热门翻页无重复；榜单缓存过期与 Redis 停用均有明确回退 |
| V5-05 | 未登录提示登录，同款无授权返回 404。点击授权同款只生成草稿，收集响应字段确认无内部参数 |
| V5-06 | 三个子任务同时结束，重启扫描器后只出现一条批次消息。断网后恢复能从列表补齐。账号切换无跨用户消息 |
| V5-07 | 390 px 宽度可操作点赞、取消、同款和撤回。20 张卡片首屏请求不下载原图，缩略图失败可重试 |
| V5-08 | 同一作品有 13 个点赞和 23 个收藏，得分 13。取消收藏后得分仍为 13。记录索引计划，榜单写入失败不发布半份快照 |
| V5-09 | 同一账号向两个实例并发发起三条通知流，最多两条成功。断线后名额可回收，迟到清理不影响新连接。模拟限频组件和榜单分别故障，验证降级、撤回和权限边界 |
