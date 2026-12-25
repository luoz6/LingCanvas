# 公开目录缓存与 Canal 同步

## 读写路径

应用、套餐和模板列表先查进程内 Caffeine，再查普通 Redis，未命中时查 MySQL。模板按完整公开列表缓存，再按应用编号筛选。缓存键数量固定，用户输入不会增加键数。

| MySQL 表 | Redis 键后缀 | 消费服务 |
| --- | --- | --- |
| ai_campaign_db.ai_application、application_model | {applications} | Campaign |
| ai_campaign_db.credit_package | {packages} | Campaign |
| ai_creation_db.creation_template、template_head | {templates} | Creation |

键前缀为 `lc:<AI_ENV>:catalog:v1:`。活动首页以 `AI_CAMPAIGN_LIST_CACHE_MS` 在 Campaign 进程内短暂保留，默认 500 毫秒，设为 0 可关闭。缓存包含下一页游标，且在本页最早结束的活动到期时失效。有游标、自定义页大小或 `availableOnly=true` 的请求继续直查。购买事务、余额、创作报价、模板版本校验和用户相关数据均绕开目录缓存。抢购令牌桶继续使用独立的 campaign-redis。登录和渠道数据不进入目录消息。

MySQL 事务提交后，Canal 读取 ROW binlog，按五张表过滤，将 flat JSON 发往 RocketMQ 普通主题 `ai-catalog-cdc`。两个服务各有一个消费组，按库表白名单处理。消费者先原子删除对应列表的 L2 Redis 缓存与加载租约、清除本机 L1 Caffeine，再通过普通目录 Redis 的 Pub/Sub 频道 `lc:<AI_ENV>:catalog:v1:evict` 向同环境其他副本广播 L1 失效事件（携带实例标识跳过自身回环），再次读取时从 MySQL 重建。重复、乱序消息可能增加查询次数，但不会将旧事件中的字段写回。事务业务消息仍使用原有 Outbox。

## 按业务设置过期时间

这些初始值按数据过期的影响选取。Caffeine 的时长限制其他副本继续使用旧值的时间，Redis 的时长决定 Canal 延迟或丢消息时多久会重新查库。正常变更由消息提前清除。

| 数据 | Caffeine 最长 | Redis 每次写入 | 选择依据 |
| --- | --- | --- | --- |
| 算力套餐 | 500 毫秒 | 24～30 秒 | 展示价格和算力点数直接影响购买选择。交易仍按套餐版本查库校验。 |
| 创作模板 | 2 秒 | 90～120 秒 | 模板含多组风格和参数，读取要解析 JSON。报价和提交独立校验版本。 |
| 应用及模型关联 | 5 秒 | 240～300 秒 | 入口配置较稳定，实际模型资格由创作服务单独检查。 |
| 上述任一完整列表为空 | 500 毫秒 | 5 秒 | 临时空目录应及时恢复，同时避免持续回源。 |

实现集中在 [CatalogCache.java](../lingcanvas-ai/lingcanvas-ai-trade/src/main/java/com/lingcanvas/ai/catalog/CatalogCache.java)。Redis 在区间内随机取整秒，访问不续期。Lua 在一次调用中读取数据和剩余毫秒数，一级缓存使用本地时长和剩余有效期的较小值，从发起读取时开始计时。比如应用目录在 Redis 只剩 200 毫秒，提到本地后也最多还能使用 200 毫秒。没有过期时间的异常目录键会被清除。

## 一致性边界

- Caffeine 合并单进程并发加载。收到 Canal 消息的实例立即删除 L2 Redis 并清除本机 Caffeine，同时向普通目录 Redis 频道 `lc:<AI_ENV>:catalog:v1:evict` 发布广播，同一服务其他副本订阅该频道后立即清除各自的本地条目（不占用 `campaign-redis`）。若 Redis Pub/Sub 瞬时不可用或连接重连期间丢通知，其余副本仍由短本地 TTL（500 毫秒～5 秒）兜底刷新。前端已渲染的数据要等下次请求才会更新。算力页的 30 秒轮询只刷新活动，常规套餐在进入页面或遇到价格冲突时重新请求。
- Redis 故障或未取得加载租约时，数据库查询结果只在本地保留最多 1 秒，同时受该目录和空结果的更短时长限制。该降级仅适用于目录读取，不改变网关鉴权或抢购限流的故障策略。
- 缓存未命中时用 5 秒的 Redis 租约协调实例。等待约 80 毫秒仍拿不到租约的读者可回源，但不写 Redis。消费者用一条 DEL 同时清除缓存和加载租约。回填 Lua 校验随机令牌，已被撤销或超时的旧写入会被拒绝。该路径重新查询数据库，并跳过本次本地回填。
- 消费失败返回 FAILURE，由 RocketMQ 重投。排查积压和死信时检查 `lc-<AI_ENV>-catalog-campaign`、`lc-<AI_ENV>-catalog-creation`。Canal 停机、binlog 过期或消息丢失时，TTL 可让后续访问重新加载。没有同步读己之写的保证。
- DDL 不参与通知。变更缓存结构时升级键前缀版本。不要依赖 DDL、TRUNCATE 或关闭 binlog 的批量导入来触发失效。

## 本地验证

在 `deploy/ai/.env` 设置 `AI_CATALOG_CACHE_ENABLED=true`。运行以下命令需要已启动的 Docker Desktop 和 PowerShell 7.2+。

```powershell
./scripts/ai/Start-V0.ps1
./scripts/ai/Test-CatalogCdc.ps1
$env:AI_CATALOG_REDIS_TEST='true'
mvn -Pai -pl ':lingcanvas-ai-trade' -am '-Dtest=CatalogCacheTest,CatalogRedisTest' '-Dsurefire.failIfNoSpecifiedTests=false' test
```

本地脚本首次启动时生成独立的 AI_CANAL_PASSWORD。Canal 复制账号需要全局复制权限以及五张表的 SELECT 权限。复制权限可读取实例级 binlog，表过滤只约束投递范围。请在隔离网络中运行，避免对公网暴露 MySQL 和消息队列。Canal 游标卷对应当前 MySQL 实例，不能在项目之间混用。

验证脚本只操作随机编号的 DRAFT 草稿，结束后清理。它先预热缓存，再更新数据库，检查原剩余 TTL 至少为 20 秒的缓存是否在 12 秒内失效，随后检查重新加载后的 TTL 范围。运行期间请避免其他客户端持续刷新列表。

如果单元测试通过，运行中的服务却仍使用旧 TTL，请检查两个服务包内的 `BOOT-INF/lib/lingcanvas-ai-trade-*.jar`。修改共享模块后可用 `Start-V0.ps1` 完整构建，或在手动执行 Maven 的 `package` 时加上 `-Dmaven.jar.forceCreation=true` 强制重新打包，再重启 Campaign 和 Creation。

```powershell
docker compose -f deploy/ai/compose.yaml --profile cdc exec -T canal tail -n 30 /home/admin/canal-server/logs/example/example.log
docker compose -f deploy/ai/compose.yaml --profile ai logs --tail 80 campaign creation
docker compose -f deploy/ai/compose.yaml exec -T redis redis-cli --scan --pattern 'lc:*:catalog:v1:*'
```

关闭时将开关改为 false，重新启动两个业务服务，并用 `docker compose -f deploy/ai/compose.yaml --profile cdc stop canal` 停止采集。保留游标卷以便恢复。
