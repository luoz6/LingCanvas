# V9.2 D03 预占恢复容量计算表与索引执行计划基线

> 对应任务：`D01`、`D02`、`D03`（整改方案第 6 节、执行清单 D 阶段）。  
> 开发期仅给出推导公式、理论估算与真实 MySQL 8.0 `EXPLAIN` 验证；**实测数值列一律留空，由独立测试人员在 H 阶段带压实验后填入**。

---

## 1. 分类配额与复查周期参数（代码生效值）

| 类别 (`recovery_kind`) | 含义 | 单页基础配额 (`BATCH_SIZE = 64`) | 空闲额度借用优先级 | 复查调度规则 |
|---|---|---|---|---|
| `0` (`terminal_hint`) | 未绑单但已收到终态事件 (`unverified_order_no IS NOT NULL`) | 16 (25%) | 第 2 顺位借用 | 立即查 Order 核实，首次绑定前不接受事件直接终态 |
| `1` (`unbound`) | 普通未绑单 (`order_no IS NULL AND unverified_order_no IS NULL`) | 32 (50%) | 第 1 顺位借用（保普通首绑不被挤占） | 首次检查约预占后 3 秒；认领租约 `min(create_by, now+15s)` 或 `now+60s` |
| `2` (`bound`) | 已绑单待支付 / 关单中 (`order_no IS NOT NULL`) | 16 (25%) | 第 3 顺位借用（未绑空时最多可满借至 64） | `PENDING_PAYMENT`: `min(now+5m, expire_at+30s) + jitter(0..15s)`，逾期后 `30s -> 60s -> 120s -> 300s` 有界退避；`CLOSING`: `30s + jitter(0..10s)`，过 `expire_at+2m` 后 `30s -> 60s -> 120s` 有界退避；仅 `SOLD`/`RELEASED` 后置 `next_check_at = NULL` |

---

## 2. 容量估算公式

单秒所需恢复处理量（条/秒）：

$$
R_{\text{req}} = \underbrace{\frac{S_{\text{hint}}}{I_{\text{hint}}} + \frac{S_{\text{unbound}}}{I_{\text{unbound}}} + \frac{S_{\text{pending}}}{I_{\text{pending}}} + \frac{S_{\text{closing}}}{I_{\text{closing}}}}_{\text{每类存量 / 复查间隔}} + \underbrace{\lambda_{\text{new}}}_{\text{新增首次绑单检查}} + \underbrace{R_{\text{retry}}}_{\text{失败/预算拒绝/超窗重试}}
$$

其中：
- $S_{\text{pending}} \approx \lambda_{\text{new}} \times \bar{T}_{\text{unpaid}}$（$\bar{T}_{\text{unpaid}}$ 为平均未支付停留时长；若支付率 $p$ 在 $t_p$ 秒内支付、取消率 $c$ 在 $t_c$ 秒内取消、其余 $(1-p-c)$ 在订单超时 $T_{\text{exp}}=900\text{s}$ 自然到期，则 $\bar{T}_{\text{unpaid}} = p \cdot t_p + c \cdot t_c + (1-p-c) \cdot T_{\text{exp}}$）。
- $I_{\text{pending}} \approx 300\text{s}$（前两轮 5 分钟复查，到期前最后一轮对齐 `expire_at + 30s`）。
- $S_{\text{closing}} \approx \lambda_{\text{new}} \cdot (1 - p) \cdot \bar{T}_{\text{closing}}$，$I_{\text{closing}} = 30\text{s}$。
- 单实例扫描上限（`MAX_BATCHES_PER_SCAN = 8`，`BATCH_SIZE = 64`，`fixedDelay = 1s`）：

$$
C_{\text{instance}} = \frac{8 \times 64}{T_{\text{scan\_work}} + 1.0\text{s}} \quad (\text{条/秒})
$$

> 注意：`512` 仅是单轮条数上限，实际吞吐必须扣除 8 批的 DB 认领 + `batch-lookup-v2` RPC + 批量绑单耗时 $T_{\text{scan\_work}}$。

---

## 3. 理论估算参考表（默认参数：15 分钟到期，300s 复查，50% 支付@30s、20% 取消@60s、30% 自然到期@900s）

在该分布下：$\bar{T}_{\text{unpaid}} = 0.5 \times 30 + 0.2 \times 60 + 0.3 \times 900 = 297\text{s}$；假设 $\bar{T}_{\text{closing}} = 2\text{s}$、重试率 2%：

| 场景 ($\lambda_{\text{new}}$) | 稳态 $S_{\text{pending}}$ | 已绑复查需求 ($S_{\text{pending}}/300 + S_{\text{closing}}/30$) | 新增首次检查 ($\lambda_{\text{new}}$) | 重试余量 (2%) | 合计需求 $R_{\text{req}}$ (条/秒) | 折合 `batch-lookup-v2` (批/秒, 64/批) | 1 实例扫描耗时假设 $T_{\text{scan\_work}}=0.6\text{s}$ 时可用能力 ($512/1.6$) | **H 阶段实测值（待 QA 填写）** |
|---:|---:|---:|---:|---:|---:|---:|---:|---|
| 100 QPS | ~29,700 | ~102 /s | 100 /s | ~4 /s | ~206 /s | ~3.2 批/s | 320 /s (余量充足) | _待 H 填写_ |
| 150 QPS | ~44,550 | ~154 /s | 150 /s | ~6 /s | ~310 /s | ~4.8 批/s | 320 /s (接近单实例上限) | _待 H 填写_ |
| 200 QPS | ~59,400 | ~205 /s | 200 /s | ~8 /s | ~413 /s | ~6.5 批/s | 320 /s (需 2 实例或校准周期) | _待 H 填写_ |

### 3.1 H 阶段实测校准登记表（开发期留空，禁止伪造）

| 观测指标 (Micrometer) | 100 QPS 实测 | 150 QPS 实测 | 200 QPS 实测 | 校准判据 |
|---|---|---|---|---|
| 实际支付率 / 取消率 / 自然到期率 | _待 H 填写_ | _待 H 填写_ | _待 H 填写_ | 用于重算 $\bar{T}_{\text{unpaid}}$ |
| `lingcanvas.campaign.recovery.stock.by_kind` (`terminal_hint` / `unbound` / `bound`) | _待 H 填写_ | _待 H 填写_ | _待 H 填写_ | 核对三类存量曲线 |
| `lingcanvas.campaign.recovery.due.by_kind` | _待 H 填写_ | _待 H 填写_ | _待 H 填写_ | `unbound` 与 `terminal_hint` 不得持续攀升 |
| `lingcanvas.campaign.recovery.overdue.seconds.by_kind` | _待 H 填写_ | _待 H 填写_ | _待 H 填写_ | `unbound` 必须远低于 30s 准入保护线 |
| `lingcanvas.campaign.recovery.scan.duration` (P50 / P99 / Max) | _待 H 填写_ | _待 H 填写_ | _待 H 填写_ | 计算实际 $T_{\text{scan\_work}}$ |
| `lingcanvas.campaign.recovery.rpc{path=batch_v2}` (ok / error / unsupported) | _待 H 填写_ | _待 H 填写_ | _待 H 填写_ | 错误率与 `order.lookup` P99 |
| `lingcanvas.campaign.recovery.claim.{candidates,acquired,skipped}` | _待 H 填写_ | _待 H 填写_ | _待 H 填写_ | 多实例重叠率 = `skipped / candidates` |
| `lingcanvas.campaign.recovery.lease.expired` & `retries{reason}` | _待 H 填写_ | _待 H 填写_ | _待 H 填写_ | 租约超时与重试占比 |
| `lingcanvas.campaign.recovery.overdue.warn{status}` | _待 H 填写_ | _待 H 填写_ | _待 H 填写_ | 限频告警次数与丢消息恢复延迟 |

> **红线**：若实测显示 5 分钟复查仍超预算或漏消息恢复过慢，只能调整恢复周期或扩展恢复独立容量，**禁止放宽 `CampaignPressure` 的 30 秒准入保护线来掩盖积压**。

---

## 4. 真实 MySQL 8.0 分类索引 `EXPLAIN` 验证记录

测试样本：同一活动 `campaign_reservation` 写入 2,000 条 `RESERVED` 到期记录（1,800 条 `bound` + 150 条 `unbound` + 50 条 `terminal_hint`），执行 `ANALYZE TABLE` 后对比：

### 4.1 迁移前（仅原有 `ix_terminal_binding` 与 `ix_reservation_check`）

| 查询类别 | 使用索引 (`key`) | `type` | 预估扫描行 (`rows`) | `filtered` | `Extra` | 问题 |
|---|---|---|---:|---:|---|---|
| `terminal_hint` | `ix_terminal_binding` | `range` | 50 | 3.33% | `Using temporary; Using filesort; Using join buffer (hash join)` | `unverified_order_no IS NOT NULL` 为范围条件，无法按 `next_check_at` 顺序扫描且需回表判断 `order_no IS NULL` |
| `unbound` | `ix_reservation_check` | `range` | **2,000** | **1.00%** | `Using temporary; Using filesort; Using join buffer (hash join)` | **必须扫过全部 1,800 条 `bound` 记录并回表过滤 `order_no IS NULL` + 文件排序** |
| `bound` | `ix_reservation_check` | `range` | 2,000 | 90.00% | `Using index condition; Using where` | 需回表过滤 `order_no IS NOT NULL` |

### 4.2 迁移后（新增幂等迁移 [40-reservation-recovery-kind-index.sql](../sql/ai/40-reservation-recovery-kind-index.sql)）

新增虚拟生成列 `recovery_kind`（`order_no IS NOT NULL -> 2`；`unverified_order_no IS NOT NULL -> 0`；否则 `1`）及覆盖索引 `ix_reservation_recovery_kind(status, recovery_kind, next_check_at, reservation_id, campaign_id)`，配合 `STRAIGHT_JOIN campaign_runtime`：

| 查询类别 | 使用索引 (`key`) | `type` | `filtered` | `Extra` | 收益 |
|---|---|---|---:|---|---|
| `terminal_hint` (`recovery_kind=0`) | `ix_reservation_recovery_kind` | `range` | 100.00% | `Using where; Using index` | **覆盖索引、零回表、零 filesort**，仅扫本类前 `LIMIT` 条 |
| `unbound` (`recovery_kind=1`) | `ix_reservation_recovery_kind` | `range` | 100.00% | `Using where; Using index` | **覆盖索引、零回表、零 filesort**，不再受大量 `bound` 存量拖累 |
| `bound` (`recovery_kind=2`) | `ix_reservation_recovery_kind` | `range` | 100.00% | `Using where; Using index` | **覆盖索引、零回表、零 filesort**，仅扫本类前 `LIMIT` 条 |
| `NULL next_check_at` 异常巡检 | `ix_reservation_check` | `ref` | 100.00% | `Using where; Using index` | 复用现有索引 O(log N) 覆盖点查 |
