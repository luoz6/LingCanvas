# V9.1 秒杀链路优化后三轮压测完整报告（100 / 150 / 200 QPS）

> **测试日期**：2026-12-23  
> **测试脚本**：`scripts/ai/Test-CampaignLoad.py`（模式 `REDIS_MQ`，每轮持续 30 秒，叠加 `200 QPS` 查单并发，每轮结束后自动执行全量原键查单、抽样付款+发算力、抽样取消+库存回补以及全链路库存/订单/流水守恒校验）  
> **测试环境**：单机 Windows Docker Desktop（Linux 容器），MySQL 8（严格落盘 `innodb_flush_log_at_trx_commit=1`，`innodb_buffer_pool_size=512M`）、Redis、RocketMQ 5、微服务全部运行在本机。  
> **配套原始 JSON 数据**：[ai-v91-loadtest-raw.json](./ai-v91-loadtest-raw.json)

---

## 一、核心结论

1. **同参数 100 QPS 对比**：优化后受理率从 **8.97%** 提升至 **97.77%**（269 → **2,933** 单），HTTP 503 准入不可用从 439 降至 **0**，有效成单吞吐从 7.78 单/秒提升至 **96.60 单/秒（+11.4 倍）**，建单 P99 延迟从 22,443 ms 降至 **1,265 ms（-94.4%）**，队列排空耗时从 4.51 s 降至 **0.32 s**。
2. **150 QPS 甜点满分位**：4,500 笔写请求实发 4,500 笔，受理 **4,484 笔（99.64%）**，仅 16 次背压，有效吞吐 **146.08 单/秒**，建单 P99 **1,031 ms**，队列排空 **0.41 s**。
3. **200 QPS 极限探底**：6,000 笔写请求实发 5,999 笔，受理 **4,779 笔（79.65%）**，有效吞吐稳定在 **154.98 单/秒**（探出本机单容器 MySQL 严格刷盘的物理写入天花板），超出部分由背压机制平稳拒绝（1,220 次 `campaign_busy`），**无雪崩、无消息重试积压、排空仅 0.35 s**。
4. **强一致与守恒校验**：三轮优化后压测全部做到 `durable_without_202 = 0`、`retried = 0`、`reclaimed = 0`，全量原键回查 100% 可支付，抽样支付发放算力与取消回补库存 100% 通过守恒核对。

---

## 二、核心指标总表（优化前基线 vs 优化后三轮）

| 指标 | 优化前基线（100 QPS） | 优化后第 1 轮（100 QPS） | 优化后第 2 轮（150 QPS） | 优化后第 3 轮（200 QPS） |
| :--- | ---: | ---: | ---: | ---: |
| 活动 ID (`campaign`) | `815988074038955168` | `881199185943522789` | `843863118583482817` | `862987525930909592` |
| 计划请求 / 并发线程 / 时长 | 3,000 / 64 / 30s | 3,000 / 64 / 30s | 4,500 / 96 / 30s | 6,000 / 128 / 30s |
| 实际发出请求 (`sent_requests`) | 2,682 *(饱和 318)* | 2,955 *(饱和 45)* | **4,500** | **5,999** *(miss 1)* |
| 成功受理 (`HTTP 202` / 落单数) | 269 | **2,933** | **4,484** | **4,779** |
| 受理率 (`offered_acceptance_ratio`) | 8.97% | **97.77%** | **99.64%** | **79.65%** |
| 网关限流 (`gateway_busy`) | 0 | **0** | **0** | **0** |
| 活动背压 (`campaign_busy` 429) | 1,974 | 22 | 16 | 1,220 |
| 准入不可用 (`admission_unavailable` 503) | 439 | **0** | **0** | **0** |
| 含排空有效吞吐 (`orders_per_second_with_drain`) | 7.78 单/秒 | **96.60 单/秒** | **146.08 单/秒** | **154.98 单/秒** |
| 队列排空耗时 (`order_drain_s`) | 4.51 s | **0.32 s** | **0.41 s** | **0.35 s** |
| 压测耗时 (`elapsed_s`) | 30.07 s | 30.05 s | 30.29 s | 30.48 s |
| 幽灵持久化 (`durable_without_202`) | 0 | **0** | **0** | **0** |

---

## 三、端到端与分阶段延迟明细（单位：ms）

| 阶段 / 指标 | 优化前（100 QPS） | 优化后 100 QPS | 优化后 150 QPS | 优化后 200 QPS |
| :--- | ---: | ---: | ---: | ---: |
| **受理响应 `admission_ms.accepted`** (P50 / P95 / P99) | 217.9 / 374.9 / 3,357.7 | **48.3 / 121.6 / 719.9** | **108.2 / 283.0 / 425.1** | **240.7 / 417.4 / 494.7** |
| **背压拒绝 `admission_ms.campaign_busy`** (P50 / P95 / P99) | 110.0 / 582.1 / 3,684.4 | 1,182.6 / 1,449.0 / 1,500.3 | 350.6 / 404.1 / 404.1 | 773.6 / 1,018.0 / 1,112.1 |
| **预占确认 `reservation_ms`** (P50 / P95 / P99) | 6,985 / 16,947 / 22,392 | **188 / 471 / 730** | **373 / 599 / 717** | **427 / 720 / 1,013** |
| **全链路建单 `order_create_ms`** (P50 / P95 / P99) | 7,042 / 17,006 / 22,443 | **338 / 823 / 1,265** | **645 / 895 / 1,031** | **707 / 1,006 / 1,332** |
| `ai-campaign-confirm` 发出延迟 P50 / P99 | 68 / 750 | 138 / 499 | 153 / 390 | 150 / 363 |
| `ai-campaign-confirm` 消费登记 P50 / P99 | 6,979 / 22,385 | 148 / 597 | 226 / 533 | 267 / 854 |
| `ai-campaign-confirm` 业务落库 P50 / P99 | 5 / 13 | 38 / 196 | 140 / 267 | 162 / 294 |
| `ai-campaign-confirm` 重试 / 回收 (`retried/reclaimed`) | 67 / 67 | **0 / 0** | **0 / 0** | **0 / 0** |
| `ai-order-create` 发出延迟 P50 / P99 | 58 / 122 | 157 / 325 | 224 / 408 | 236 / 370 |
| `ai-order-create` 消费登记 P50 / P99 | 62 / 1,123 | 138 / 467 | 225 / 387 | 242 / 373 |
| `ai-order-create` 业务落库 P50 / P99 | 1 / 54 | **0 / 10** | **0 / 2** | **0 / 2** |
| `ai-order-create` 重试 / 回收 (`retried/reclaimed`) | 0 / 0 | **0 / 0** | **0 / 0** | **0 / 0** |

---

## 四、内部运行态计时器、Outbox 峰值与数据库锁统计

| 运行态指标 | 优化前（100 QPS） | 优化后 100 QPS | 优化后 150 QPS | 优化后 200 QPS |
| :--- | ---: | ---: | ---: | ---: |
| `outbox_backlog_peak` / 最老消息峰值 ms | 1 / 84 | 37 / 344 | 35 / 394 | 58 / 311 |
| `confirm_outbox_backlog_peak` / 最老消息峰值 ms | 13 / 14,389 | 68 / 516 | 36 / 457 | 37 / 450 |
| `confirm_transaction` 批次次数 / 平均耗时 ms | 356 *(逐条)* / 20.99 | **441 批** / 107.60 | **185 批** / 303.45 | **173 批** / 331.76 |
| `confirm_stock_transaction` 批次次数 / 平均耗时 ms | 269 / 3.86 | 441 / 44.83 | 185 / 147.92 | 173 / 163.02 |
| `confirm_commit` 平均耗时 ms | 17.41 | 27.05 | 27.21 | 28.10 |
| `confirm_delivery_age` 平均 ms | 6,528.02 | **59.65** | **109.51** | **156.63** |
| `confirm_activity_wait` 平均 ms | 121.76 | **0.005** | **0.002** | **0.002** |
| `confirm_db_permit` 平均 ms | 54.12 | **0.004** | **0.004** | **0.003** |
| `confirm_redeliveries` 重投次数 | 129 | **0** | **0** | **0** |
| `campaign_pool_acquire_mean_ms` | 0.002 | 0.004 | 0.002 | 0.002 |
| `mysql_global_row_lock_wait_ms` (MySQL 实例累计增量) | 41 | 54,936 | 204,202 | 224,540 |

---

## 五、全量核对与终态探针（库存与账务守恒）

每轮发压完成后，脚本逐笔回查所有 `HTTP 202` 请求，并执行 1 笔真实支付发算力 + 1 笔取消订单回补库存：

| 轮次 | 原键回查 (`gateway_202_lookups` / `payable`) | 支付+发算力耗时 | 终态库存守恒 (`remaining + reserved + sold = stock`, `released`) | 核对结论 |
| :--- | :---: | :---: | :--- | :---: |
| 优化前 100 QPS | 269 / 269 | 2.67 s | `2732 + 267 + 1 = 3000`, `released = 1` | PASS |
| **优化后 100 QPS** | **2,933 / 2,933** | 15.95 s | `68 + 2931 + 1 = 3000`, `released = 1` | **PASS** |
| **优化后 150 QPS** | **4,484 / 4,484** | 34.22 s | `17 + 4482 + 1 = 4500`, `released = 1` | **PASS** |
| **优化后 200 QPS** | **4,779 / 4,779** | 31.03 s | `1222 + 4777 + 1 = 6000`, `released = 1` | **PASS** |

---

## 六、本轮核心优化改动清单（保持强一致与零超卖）

1. **确认链路微批化**：`CampaignConfirmation` 由单条 `PushConsumer` 升级为 RocketMQ `SimpleConsumer` 微批拉取（单批最多 32 条、按活动归组），将原逐条扣减合并为单事务批量扣减 `UPDATE campaign SET available = available - M`、批量写入预占与 Outbox（`CampaignReservations.recordReservationsBatch` + `LocalEvents.appendBatch`），失败时自动降级逐条兜底。
2. **后台绑定与 Redis 投影批量化**：`OrderController` 新增 `POST /internal/orders/batch-lookup`（单次最多 64 笔）；`ReservationRecovery` 批量核验绑定（批大小 16 → 64，扫描间隔缩短至 1000ms）；`CampaignQueueRedis` 引入 Redis Pipeline 批量执行。
3. **热路径减载**：`REDIS_MQ` 开放态跳过冷 MySQL 幂等预查，交由 `reserve.lua` 与 T1 唯一索引兜底；`OutboxRelay` 空闲合并休眠从 40ms 降至 10ms；`CampaignDbBudget` 按连接池容量（16/24）解锁并发许可。
4. **容器与数据库参数调优**：MySQL 调整 `innodb_buffer_pool_size=512M`、`innodb_log_file_size=256M`、`innodb_io_capacity=2000/4000`、`max_connections=300`（保持 `innodb_flush_log_at_trx_commit=1` 严格落盘）；Campaign/Order/Gateway 扩容至 `4 vCPU / 512m`，连接池 `24 / 16`，单活动限流 `200 / 400`，最大排队 `1024`。

---

## 七、复现命令

```powershell
# 优化后第 1 轮：100 QPS × 30s + 200 QPS 查单
python -B scripts/ai/Test-CampaignLoad.py --mode REDIS_MQ --arrival-rate 100 --duration 30 --workers 64 --lookup-qps 200

# 优化后第 2 轮：150 QPS × 30s + 200 QPS 查单
python -B scripts/ai/Test-CampaignLoad.py --mode REDIS_MQ --arrival-rate 150 --duration 30 --workers 96 --lookup-qps 200

# 优化后第 3 轮：200 QPS × 30s + 200 QPS 查单
python -B scripts/ai/Test-CampaignLoad.py --mode REDIS_MQ --arrival-rate 200 --duration 30 --workers 128 --lookup-qps 200
```

> 瓶颈说明：在 200 QPS 下，后端 RocketMQ 消费与 Outbox 积压峰值仅 37~58 条、排空 0.35s，瓶颈已不再是异步确认或建单链路，而是单机 Docker 虚拟盘下 T1 同步事务强刷盘（`innodb_flush_log_at_trx_commit=1`）+ 16 桶配额行锁竞争（实测单机物理上限约 ~155 单/秒）。
