# 灵绘 V4.2 批量受理验收

## 接口

在模板工作台获取报价。向 `POST /api/batches` 发起请求时，使用登录头和 `Idempotency-Key`，并在原预览输入中加入服务器返回的 `pricingVersion` 和 `previewHash`。成功时返回 `202`、批次 ID、总点数，以及按风格选择顺序返回的任务 ID。

提交结果不明确时，先使用 `GET /api/batches/by-request/{requestId}` 查证。收到 `404` 后可以手动重发原请求。用 `GET /api/batches/{batchId}` 查询当前状态和冻结、消费、返还点数。

## 账务和并发断言

| 场景 | 验收断言 |
| --- | --- |
| V4-01 的受理与结算 | 账户 100 点受理三张 10 点图片，账户变为可用 70、冻结 30。两成功一失败后，可用 80、消费 20、冻结 0 |
| V4-02、V4-09 | 余额不足、试用次数字段超限、试用预算不足和第二次 Outbox 写入失败，均无任务、批次和流水增量 |
| V4-03 | 20 路同键并发返回同一批次。调价后重放仍返回原结果。同键变更输入返回 409 |
| V4-07 的报价复核 | 调价后旧报价无法受理，原请求可以查询。旧单图请求的摘要仍可重放 |
| V4-11 | 第四个未完成批次返回 429。已有 17 张未完成图片时并发提交两个单图只接受一个。隔离中的渠道尝试继续占用个人并发 |

隔离测试覆盖上述事务断言。前端测试覆盖提交前保存请求快照、网络异常后按请求号查询、按原参数重发、清除已确认的快照，以及切换账号后丢弃迟到响应。网关联调脚本仅使用演示模型。 [CreationBatchTest](../lingcanvas-ai/lingcanvas-ai-creation-service/src/test/java/com/lingcanvas/ai/creation/CreationBatchTest.java) · [batch.spec.ts](../lingcanvas-web/src/__tests__/batch.spec.ts) · [Test-Batch.ps1](../scripts/ai/Test-Batch.ps1)

`mvn -Pai clean package` 通过，170 项测试通过，6 项按环境条件跳过。前端 28 项测试和生产构建通过。隔离 Compose 空库初始化、隔离测试库连续两次迁移和真实网关演示模型提交均通过。浏览器检查了 1440 px 和 390 px 下的访客工作台，登录后的确认与请求恢复由前端自动化覆盖。

## 上线开关

先暂停 Creation 领取，运行编号 19 的迁移回填已有渠道槽位，再启动新版。通过 `AI_BATCH_ENABLED=true` 开启批量受理，关闭时已受理的任务继续执行和结算，按请求号查询和批次进度可继续使用。个人图片、批次积压和渠道并发默认分别为 18、3、2。 [迁移](../sql/ai/19-creation-batches.sql)
