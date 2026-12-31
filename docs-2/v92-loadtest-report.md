# LingCanvas V9.2 秒杀链路独立压测与验收报告

- **报告日期**：2026-12-30
- **交接基准**：仓库 `https://github.com/luoz6/LingCanvas.git`，分支 `main`，压测工具提交 `c621aad791b18a9c46744dc94736e28286cc3952`
- **执行依据**：`docs-2/压测交接2.md`、`docs-2/v91-issues-summary.md`、`docs-2/v92-g02-qa-handoff.md`、`docs-2/v92-f13-build-and-switch-playbook.md`、`docs-2/v92-execution-plan.md`
- **执行范围说明**：经用户明确确认执行**方案 A（核心验证裁剪版）**——完整完成环境检查、三版本纯净构建与 10 制品核验、G03 真实 Docker 全量冒烟、H01（100 QPS 完整 5 组 A/A + 5 组 AB/BA 对照、150/200 QPS 各 1 组 AB 快筛、F13 可观测开销对照）、H02（150 QPS 三版本及 32/16/8 批量矩阵）、H03（少库存售罄 / 200 QPS 实时查单 / 默认 10,000 容量探针）、H04（Broker 5s 短停 + 独立 MySQL/Redis 全量 F01～F10 故障注入 53 项回归）、H05（150 QPS×30m 纯建单预算拦截留证 + 混合预算通过留证 + 100 QPS×180s 纯建单与混合长稳及锁/Outbox 采样）。方案 A 之外的长时重复项（H01 150/200 QPS 剩余配对、H02 4/1 诊断档与复测、H05 30 分钟实跑、H06 Profile P 生产镜像复验）**均明确标记为未执行**，不作推测或外推。
- **最终上线结论**：**不具备上线条件（NO-GO，退回 I 阶段修补后复测）**。
  - **核心肯定项**：全部已执行轮次实现 **0 超卖、0 重复发算力、0 丢单、100% 库存状态守恒与流水守恒**；Stage B 批次故障隔离/毒消息/真进程强杀（F01～F10，53/53 PASS）和 Stage D 恢复扫描优化（`max_oldest_unbound_s = 4.0s`，彻底消除 V9.1 `orderAge=35s` 暂停）均获实测证实。
  - **P0 阻断缺陷 #1（V9.2 新增退化）**：Candidate B（`1943967`）将确认消费者默认线程数提升至 `AI_MQ_THREADS_CAMPAIGN_CONFIRM=3`，大于单活动并发上限 `AI_CAMPAIGN_CONFIRM_PER_ACTIVITY=2`，在 Batch=32 下持续诱发 `confirm_busy` → 未 ack 15s 不可见重投风暴 → `CampaignPressure` 触发 `queueAge>=15s` 硬暂停（`divisor=0`），造成 **100/150/200 QPS 及混合负载大面积 HTTP 503**（H01 100 QPS 正式判定 `FAIL_CORRECTNESS_OR_503`，`b_admission_503_total=1,115`，对照组 Benchmark A 与 Control B-only 全程 **0 次 503**）。
  - **P0 阻断缺陷 #2（P1-07 履约延迟根因实证）**：H05 100 QPS 混合压测（5,120 笔真实支付）实测 `paid_to_grant` P99 高达 **343.35 秒**（超过 3 秒 SLO **114 倍**）、`paid_to_fulfilled` P99 达 **346.41 秒**。`locks.json` 采样直接实证了三级 Outbox 积压链：`pay/ai-payment-confirmed`（仅 1 个发送线程，峰值 3,811 条、最大滞留 330s）→ `order/ai-order-expire`（峰值 6,454 条）与 `order/ai-order-paid`（峰值 3,924 条，共享 CORE 发送槽，最大滞留 344s）→ `creation/ai-credit-granted`（仅 1 个发送线程，峰值 1,342 条、最大滞留 101s）。

---

## 1. 测试环境、机器配置、版本及制品核验结果

### 1.1 宿主机资源与工具链核验

执行 `Test-LoadTestHost.ps1` 对 `G03`、`L`、`P` 三个 Profile 分别核验，全部返回 `ok=true`、`violations=[]`（原始证据：`E:\lc92\results\host-g03.json`、`host-l.json`、`host-p.json`）。

| 检查项 | 实测配置 / 版本 | 验收基线要求 | 结果 |
|---|---|---|---|
| 操作系统与 Docker 引擎 | Windows 宿主机 + Docker Engine `29.4.2`（Linux 容器模式） | Docker Linux 容器 | 通过 |
| Docker Compose | `v5.1.3` | Compose v2+ | 通过 |
| Docker 资源配额 | `16 vCPU` / `16,452,354,048 bytes`（`15.32 GiB` RAM） | ≥ 4 CPU / ≥ 8 GiB RAM | 通过 |
| 磁盘剩余空间（初始） | `C: 15.9 GiB`，`E: 26.8 GiB`，`F: 35.8 GiB` | 满足镜像/数据卷需求 | 通过 |
| PowerShell | 便携版 PowerShell `7.4.6`（`E:\lc92\toolchain\pwsh\pwsh.exe`） | PowerShell 7.2+ | 通过 |
| Python | `3.11.3` | Python 3.10+ | 通过 |
| JDK / Maven | Oracle JDK `17.0.12` / Apache Maven `3.9.9` | JDK 17 + Maven 3.9+ | 通过 |
| Git / Node / npm | Git `2.53.0` / Node `v22.21.0` / npm `10.9.4` | 满足工具脚本依赖 | 通过 |
| 压测工具单测 | `python -B -m unittest discover -s scripts/ai/tests -v`：**29/29 PASS**（4.78s） | 全部通过 | 通过 |
| 工具仓与候选版本差异核验 | `git diff --exit-code 1943967 -- lingcanvas-ai lingcanvas-server sql/ai`：退出码 `0` | 业务代码与 SQL 零漂移 | 通过 |

> **隔离性说明**：宿主机上原有非压测容器（`lingcanvas-ai-v0-canal-1`、`rocketmq-dashboard`、`rmqbroker`、`rmqnamesrv`）按交接手册要求保持未动；所有 QA 轮次均通过独立 `--project-name v92-qa-<hash>`、独立端口与独立卷运行，轮次间严格执行 `reset` 销毁与 `preflight` 核验，`competing_projects=[]`。全部压测结束后已清理所有 QA 容器与数据卷（`LEFT_CONTAINERS=0`，`LEFT_VOLS=0`）。

### 1.2 三个冻结版本独立构建与 10 制品核验

三个冻结版本分别在独立 worktree（`E:\lc92\benchmark-a`、`E:\lc92\control-b-only`、`E:\lc92\candidate-b`）中使用独立 Maven 构建，并通过 `Verify-ReleaseArtifacts.py` 完成全部 10 个核心制品核验，**无一修改冻结源码、无故障注入 Hook 泄漏、内嵌业务依赖 0 差异**。

| 版本角色 | Git 完整提交号 | SQL 清单与 `seed_manifest_sha256` | 验证 JAR 数 | 违规/故障泄漏 | 核验结论 |
|---|---|---|---|---|---|
| **基准 A** (`benchmark-a`) | `ea162067615234a31215ce2ebfbbf5b4598b5b5d` | `01..38` + `local-offers.sql`<br>`331672b3ca92b89d3b315ac47591a014b4292582a4c3f74cb5f77f6e9345c52c` | 10 / 10 | 0 / 0 | **PASS** (`benchmark-a.json`) |
| **对照 B-only** (`control-b-only`) | `fdd42f7345b64abf95466170bb9d2d7575332792` | `01..39` + `local-offers.sql`<br>`58753d1d39359bccea95d1e734dcd5152b387c0b1861a8c5dbf196dc027aa6e2` | 10 / 10 | 0 / 0 | **PASS** (`control-b-only.json`) |
| **候选 B** (`candidate-b`) | `1943967cf9bef0c55f60c7a11f4ddf05b69bbf71` | `01..41` + `local-offers.sql`<br>`43c82fb97918c79bbb4903f56509afd91e226306b82923a0ad82d74693d26519` | 10 / 10 | 0 / 0 | **PASS** (`candidate-b.json`) |

#### 10 个核心制品 `classes_sha256`（前 12 位）对照表

| 模块 | Benchmark A (`ea16206`) | Control B-only (`fdd42f7`) | Candidate B (`1943967`) | 差异归属说明 |
|---|---|---|---|---|
| `campaign` | `A60F91678710` | `AB825C6F6C47` | `9F666D0C8057` | A→B-only 为 Stage B；B-only→B 为 Stage C/D/E |
| `order` | `D7B58F6D75C7` | `0F1E60BE6598` | `5F8DDE91E430` | 批量查单 v2、关闭/履约事件演进 |
| `pay` | `A786C8BAF912` | `96E1B752D496` | `96E1B752D496` | B-only 与 B 字节码完全一致 |
| `creation` | `0F69F0CC4C6B` | `B41CBF4472E1` | `C6621A511D2A` | 算力发放与恢复演进 |
| `trade` | `9D6C57D1402D` | `75950DA017C0` | `DB72C03561F6` | 交易契约与异常隔离库 |
| `outbox` | `1A8C2289431C` | `54EEE00BDBA0` | `7E2CA7182A50` | Outbox 批量认领与观测指标 |
| `rocketmq` | `B8AC15E44B17` | `AD57D24A36F3` | `88B02A589575` | RocketMQ 传输与死信重放 |
| `gateway` | `F417600689B6` | `F417600689B6` | `F417600689B6` | 三版本字节码完全一致 |
| `base-data` | `2BA424631D19` | `2BA424631D19` | `2BA424631D19` | 三版本字节码完全一致 |
| `user` | `0D52550BF0A6` | `0D52550BF0A6` | `0D52550BF0A6` | 三版本字节码完全一致 |

> **G02 摘要比对核查说明（CRLF vs LF）**：`candidate-b` 的 3 个基础库 JAR（`trade`、`outbox`、`rocketmq`）原始 `classes_sha256` 与 `v92-g02-qa-handoff.md` 100% 逐字节一致；7 个服务 JAR 的原始摘要差异经逐条目 diff 验证，**100% 仅源于打包内 `application.yml` / `.lua` 资源文件行尾差异**（QA 端遵循手册 `core.autocrlf=false` 为 LF，G02 构建机为 CRLF）。将 `.yml`/`.lua` 行尾归一化后，**全部 10 个 JAR 的 `.class` 字节码与资源摘要与 G02 100% 比特级一致**（记录为工具缺陷 N-05）。

---

## 2. G03 冒烟测试及各阶段执行总览

### 2.1 G03 接收冒烟（真实 Docker + RocketMQ 5.2.0）

| 尝试轮次 | 结果 | 关键现象与处置 | 留证目录 |
|---|---|---|---|
| **Attempt 1** | **失败（冷启动崩溃）** | `campaign-1` 启动时 `RocketTransport.simpleSubscribe:124` 连接 `proxy:8081` 触发 `DEADLINE_EXCEEDED`（`1.97s [waiting_for_connection]`）无重试直接退出（记为新问题 **N-02**） | `g03-attempt1-startup-timeout` |
| **Attempt 2** | **失败（发布接口返回 200 非 409）** | Schema/Admission/Login/OutboxFailure 及 Trade 前 13 步全通过；在 `Test-Trade.ps1:412` 调用 `POST assets/.../sharing/publish` 收到 HTTP `200`（预期 `409`）。根因：`compose.yaml:364` 默认 `AI_DIRECT_PUBLISH_ENABLED=true`，而 `compose.isolated-smoke.yaml` 漏设 `false`（记为新问题 **N-03**） | `g03-attempt2-direct-publish-200` |
| **Attempt 3** | **全部通过（生成有效回执）** | 在不修改任何冻结仓代码的前提下，于当轮独立 `private.env` 中补齐 `AI_DIRECT_PUBLISH_ENABLED=false` 后重跑，全部子项 100% 通过 | `g03/g03-receipt.json`、`g03-attempt3.log` |

**有效 G03 回执摘要（`E:\lc92\results\g03\g03-receipt.json`）**：
- 项目名：`v92-qa-277ace52ab69`，版本：`1943967cf9bef0c55f60c7a11f4ddf05b69bbf71`，完成时间：`2026-12-30T07:01:25Z`
- **Preflight**：`clean=true`，`innodb_flush_log_at_trx_commit=1`，`sync_binlog=1`，RocketMQ `SYNC_FLUSH`，12 个消费者组 0 积压，`campaign-redis` 开启 AOF + `noeviction`，14 个初始种子键核验通过。
- **冒烟全链路**：`Test-Schema`（7/7）、`Test-CampaignAdmission`、`Test-Login`（12/12）、`Test-OutboxFailure`、`Test-Trade`（首单创建 45ms；覆盖抢购/支付/发算力/过期/PNG 生成/MinIO 故障恢复/Redis 故障恢复/取消重购/旧关单消息重放/缺失订单终结/迟到建单）。
- **Maven `InfrastructureTest`（5/5 PASS，0 Skipped，0 Failures）**：
  1. `originalPurchaseWinsOverConcurrentRepricingOrWithdrawal[1]`
  2. `originalPurchaseWinsOverConcurrentRepricingOrWithdrawal[2]`
  3. `verifiedDeadLetterReplayRetainsTheOriginalEnvelope`
  4. `transactionsRollbackAndConsumersDeduplicate`
  5. `relayDeliversNormalScheduledAndOverdueMessages`

### 2.2 H01～H06 各阶段执行与验收总表

| 阶段 | 子项 | 执行状态 | 验收判定 | 核心结果摘要 |
|---|---|---|---|---|
| **环境与制品** | 宿主机核验 + 3 版本 10 JAR 构建核验 | 已执行 | **PASS** | `host-{g03,l,p}` 全绿；3×10 JAR 核验通过；29/29 工具单测 PASS |
| **G03 冒烟** | 真实 Docker 全量冒烟 + `InfrastructureTest` | 已执行 | **PASS（带环境配置瑕疵 N-02/N-03）** | Attempt 3 获有效 `g03-receipt.json`（5/5 IT PASS） |
| **H01（100 QPS）** | 5 组 A/A（10 轮）+ 5 组 AB/BA（10 轮 + 1 轮归档 503） | 已执行 | **FAIL（`FAIL_CORRECTNESS_OR_503`）** | A 全程 `503=0`；B 在 `100-BA-04-b-503`（434）与 `100-AB-05-b`（1,115）爆发 503 |
| **H01（150/200 QPS）** | 各 1 组 AB 快筛（4 轮） | 已执行（方案 A 裁剪） | **FAIL（B 均出现 503）** | 150 QPS：B `503=340` vs A `0`；200 QPS：B `503=698` vs A `0` |
| **H01（150/200 剩余配对）** | 150/200 QPS 剩余 A/A 与 AB/BA（共 36 轮） | **未执行（方案 A 裁剪）** | **未执行** | 100/150/200 QPS 均已复现同一 P0 503 退化，应修补后再补齐 60 轮 |
| **H01（F13 观测开销）** | Candidate B @ 100 QPS：仅锁采样 vs 锁采样+对账 | 已执行 | **已测出明显开销差异** | 仅锁采样 `93.35` TPS（无明显开销）；开对账降至 `58.06` TPS（**-38%**） |
| **H02（批量矩阵）** | 150 QPS×30s：`A@32`、`B-only@32`、`B@32/16/8` | 已执行 | **已定位最佳批量与退化边界** | `B@32` 暴跌至 `34.60` TPS / `503=993`；`B@16` 恢复至 `94.38` TPS / `503=0` |
| **H02（复测与 4/1 档）** | 批量复测轮次与 4/1 诊断档 | **未执行（方案 A 裁剪）** | **未执行** | 待修复 `threads=3 > perActivity=2` 后重测 |
| **H03（业务边界）** | 少库存 100 / 实时查单 200 / 默认 10,000 容量探针 | 已执行 | **少库存 PASS；查单与探针受 503 阻断** | 少库存精确成交 100 单（0 超卖）；实时查单 `503=1,315`；10k 探针被 503 提前拦在 2,192 单 |
| **H04（故障注入）** | Broker 5s 短停 + 独立 MySQL/Redis F01～F10 全量回归 | 已执行 | **PASS** | Broker 短停后 5.36s 恢复、`503=0`、账实一致；F01～F10 **53/53 PASS**（含真进程强杀） |
| **H05（预算护栏）** | `150 QPS×30m` 纯建单预算拦截 + 混合预算通过 | 已执行 | **PASS（符合预期）** | 纯建单按预期被拒（`600.0 > 512 QPS`）；混合预算通过（`276.0 <= 512 QPS`） |
| **H05（180s 长稳）** | `100 QPS×180s` 纯建单 + 混合（60/20/20 + 960s 观察） | 已执行 | **纯建单 PASS；混合 FAIL（SLO & 503）** | 纯建单 `97.46` TPS/`503=0`/恢复龄 ≤4s；混合 `503=7,149`、`paid_to_grant` P99 `343.35s` |
| **H05（30m 实跑）** | `100×1800s` 纯/混、`150×1800s` 混（`150×1800s` 纯被预算拦截） | **未执行（方案 A 裁剪）** | **未执行 / 预算拦截** | 需先修复 P0 503 退化与 P1-07 Outbox 阻塞后再执行 30 分钟实跑 |
| **H06（Profile P）** | 生产发布镜像 + TLS/渠道密钥复验 | **未执行（方案 A 裁剪）** | **未执行** | 留待 I 阶段修补后作为准上线门禁复验 |

---

## 3. 各档 QPS 吞吐量、接纳率、P50/P95/P99、错误率及排空时间

### 3.1 H01 — 100 QPS A/A 噪声基线（Benchmark A `ea16206`，5 组 10 轮）

每轮配置：`TargetQps=100, Duration=30s, Planned=3000, Workers=64, Batch=32`。全部 10 轮均 `preflight_clean=true`、`ledger_ok=true`、**`503=0`、`confirm_busy=0`、`confirm_redeliveries=0`**。

| 轮次 | 实发 / 计划 | 受理 / 成单 | 含排空吞吐 (TPS) | 计划接纳率 / 实发接纳率 | 建单 P50 / P95 / P99 (ms) | 429 / 503 | 排空 (s) | 行锁等待 (ms) |
|---|---|---|---|---|---|---|---|---|
| `100-AA-01-a1` | 2,753 / 3,000 | 2,492 | 75.69 | 83.07% / 90.52% | 3,373 / 6,952 / 7,480 | 261 / 0 | 2.58 | 96,348 |
| `100-AA-01-a2` | 2,805 / 3,000 | 2,656 | 86.28 | 88.53% / 94.69% | 623 / 2,461 / 2,776 | 149 / 0 | 0.73 | 55,055 |
| `100-AA-02-a1` | 2,848 / 3,000 | 2,808 | 89.93 | 93.60% / 98.60% | 1,234 / 2,435 / 2,753 | 40 / 0 | 1.06 | 67,719 |
| `100-AA-02-a2` | 2,883 / 3,000 | 2,858 | 92.15 | 95.27% / 99.13% | 596 / 3,491 / 3,838 | 25 / 0 | 0.97 | 41,931 |
| `100-AA-03-a1` | 2,548 / 3,000 | 2,069 | 62.64 | 68.97% / 81.20% | 3,686 / 6,264 / 6,747 | 479 / 0 | 2.60 | 123,565 |
| `100-AA-03-a2` | 2,875 / 3,000 | 2,815 | 90.90 | 93.83% / 97.91% | 809 / 2,171 / 2,691 | 60 / 0 | 0.90 | 45,653 |
| `100-AA-04-a1` | 2,876 / 3,000 | 2,870 | 92.88 | 95.67% / 99.79% | 424 / 2,591 / 2,927 | 6 / 0 | 0.85 | 29,220 |
| `100-AA-04-a2` | 2,892 / 3,000 | 2,886 | 92.85 | 96.20% / 99.79% | 578 / 2,424 / 2,712 | 6 / 0 | 1.01 | 33,947 |
| `100-AA-05-a1` | 2,864 / 3,000 | 2,862 | 92.73 | 95.40% / 99.93% | 595 / 2,550 / 2,781 | 2 / 0 | 0.81 | 41,445 |
| `100-AA-05-a2` | 2,888 / 3,000 | 2,888 | 93.78 | 96.27% / 100.00% | 335 / 1,809 / 2,106 | 0 / 0 | 0.75 | 27,216 |

**A/A 配对噪声基准（`Summarize-LoadPairs.py` 输出，`h01-100-summary.json`）**：
- 吞吐相对差：中位数 `2.47%`，**Q3 参考线 `13.99%`**（IQR `12.86%`）
- 计划接纳率绝对差：中位数 `1.67 pp`，**Q3 参考线 `5.46 pp`**
- 建单 P99 相对差：中位数 `39.41%`，**Q3 参考线 `60.12%`**
- 排空时间相对差：中位数 `18.82%`，**Q3 参考线 `65.38%`**

### 3.2 H01 — 100 QPS 正式 AB/BA 配对对照（Benchmark A vs Candidate B）

全部配对均 `preflight_clean=true`、`ledger_ok=true`。

| 轮次（归属配对） | 版本 | 实发 / 计划 | 受理 / 成单 | 吞吐 (TPS) | 计划 / 实发接纳率 | 建单 P50 / P95 / P99 (ms) | 429 | **503** | 排空 (s) | `busy` / 重投 | 行锁等待 (ms) |
|---|---|---|---|---|---|---|---|---|---|---|---|
| `100-AB-01-a` | A (`ea16206`) | 2,867 / 3,000 | 2,867 | 92.65 | 95.57% / 100.00% | 295 / 1,918 / 2,268 | 0 | **0** | 0.89 | 0 / 0 | 22,494 |
| `100-AB-01-b` | B (`1943967`) | 2,812 / 3,000 | 2,717 | 87.70 | 90.57% / 96.62% | 1,134 / 4,042 / 9,052 | 95 | **0** | 0.90 | 3 / 62 | 56,903 |
| `100-BA-02-b` | B (`1943967`) | 2,904 / 3,000 | 2,904 | 93.94 | 96.80% / 100.00% | 413 / 2,193 / 2,794 | 0 | **0** | 0.86 | 0 / 0 | 34,879 |
| `100-BA-02-a` | A (`ea16206`) | 2,888 / 3,000 | 2,885 | 93.48 | 96.17% / 99.90% | 347 / 1,824 / 2,207 | 3 | **0** | 0.82 | 0 / 0 | 26,273 |
| `100-AB-03-a` | A (`ea16206`) | 2,894 / 3,000 | 2,894 | 93.78 | 96.47% / 100.00% | 336 / 1,929 / 2,199 | 0 | **0** | 0.80 | 0 / 0 | 24,324 |
| `100-AB-03-b` | B (`1943967`) | 2,894 / 3,000 | 2,894 | 93.80 | 96.47% / 100.00% | 351 / 1,812 / 2,168 | 0 | **0** | 0.82 | 0 / 0 | 32,145 |
| *`100-BA-04-b-503`* *(归档失败)* | B (`1943967`) | 2,808 / 3,000 | 2,278 | 70.70 | 75.93% / 81.13% | 1,862 / 3,139 / 9,368 | 96 | **434** | 2.20 | 5 / 66 | 61,112 |
| `100-BA-04-b` *(重跑)* | B (`1943967`) | 2,821 / 3,000 | 2,759 | 88.53 | 91.97% / 97.80% | 904 / 2,389 / 2,680 | 62 | **0** | 1.11 | 0 / 0 | 60,335 |
| `100-BA-04-a` | A (`ea16206`) | 2,878 / 3,000 | 2,872 | 92.45 | 95.73% / 99.79% | 465 / 2,540 / 2,887 | 6 | **0** | 0.90 | 0 / 0 | 31,825 |
| `100-AB-05-a` | A (`ea16206`) | 2,890 / 3,000 | 2,873 | 92.67 | 95.77% / 99.41% | 384 / 2,209 / 2,583 | 17 | **0** | 0.95 | 0 / 0 | 30,877 |
| `100-AB-05-b` | B (`1943967`) | 2,553 / 3,000 | 1,196 | **38.50** | **39.87% / 46.85%** | 5,144 / 12,228 / **15,592** | 242 | **1,115** | 1.03 | **10 / 33** | 63,682 |

**`Summarize-LoadPairs.py` 100 QPS 官方汇总结论（`E:\lc92\results\h01-100-summary.json`）**：
- **官方 Verdict**：**`FAIL_CORRECTNESS_OR_503`**
- 汇总硬门禁：`valid_pairs=5`，`ledger_failures=0`，`a_admission_503_total=0`，**`b_admission_503_total=1,115`**（注：不含归档失败轮 `100-BA-04-b-503` 的另 434 次 503；若计入则 6 轮 B 中 2 轮触发 503，总计 1,549 次）。
- 配对相对变化（B 相对 A）：
  - 吞吐：中位数 **`-4.24%`**，最差 **`-58.45%`**（`100-AB-05`），A/A Q3=`13.99%`
  - 计划接纳率：中位数 **`-3.76 pp`**，最差 **`-55.90 pp`**（`100-AB-05`），A/A Q3=`5.46 pp`
  - 建单 P99：中位数 **`+26.60%`**，Q3 **`+299.12%`**，最差 **`+503.64%`**（`100-AB-05`），A/A Q3=`60.12%`
  - 排空时间：中位数 **`+4.88%`**，最差 **`+23.33%`**（`100-BA-04`），A/A Q3=`65.38%`

### 3.3 H01 — 150 QPS & 200 QPS AB 快筛、F13 可观测开销、H02/H03/H04/H05 汇总表

| 阶段 / 轮次 | 版本 & 配置 | 计划 / 实发 | 受理 / 成单 | 吞吐 (TPS) | 计划 / 实发接纳率 | 建单 P50 / P95 / P99 (ms) | 429 | **503** | 售罄 | 排空 (s) | 核账 |
|---|---|---|---|---|---|---|---|---|---|---|---|
| **H01 150 快筛** `150-AB-01-a` | A, 150×30s, B32 | 4,500 / 4,014 | 2,799 | 83.22 | 62.20% / 69.73% | 5,063 / 9,350 / 9,745 | 1,215 | **0** | 0 | 3.51 | PASS |
| **H01 150 快筛** `150-AB-01-b` | B, 150×30s, B32 | 4,500 / 3,934 | 2,632 | 85.18 | 58.49% / 66.90% | 3,669 / 7,147 / **17,602** | 962 | **340** | 0 | 0.86 | PASS |
| **H01 200 快筛** `200-AB-01-a` | A, 200×30s, B32 | 6,000 / 5,073 | 3,035 | 90.46 | 50.58% / 59.83% | 6,050 / 8,542 / 8,806 | 2,038 | **0** | 0 | 3.40 | PASS |
| **H01 200 快筛** `200-AB-01-b` | B, 200×30s, B32 | 6,000 / 5,052 | 2,875 | 93.42 | 47.92% / 56.91% | 5,282 / 14,199 / **18,755** | 1,479 | **698** | 0 | 0.74 | PASS |
| **F13 观测** `100-obs-locks` | B, 100×30s + 锁采样 | 3,000 / 2,879 | 2,879 | **93.35** | 95.97% / 100.00% | 486 / 1,712 / 1,950 | 0 | **0** | 0 | 0.78 | PASS |
| **F13 观测** `100-obs-locks-recon` | B, 100×30s + 锁采样 + 对账 | 3,000 / 2,742 | 2,418 | **58.06** | 80.60% / 88.18% | 1,073 / 3,277 / **7,218** | 324 | **0** | 0 | **10.97** | PASS |
| **H02** `a-b32` | A, 150×30s, **B32** | 4,500 / 4,194 | 3,774 | **114.97** | 83.87% / 89.99% | 3,353 / 4,352 / 4,584 | 420 | **0** | 0 | 2.42 | PASS |
| **H02** `bonly-b32` | B-only, 150×30s, **B32** | 4,500 / 4,055 | 2,877 | 91.11 | 63.93% / 70.95% | 3,582 / 7,199 / 7,644 | 1,178 | **0** | 0 | 1.29 | PASS |
| **H02** `b-b32` | B, 150×30s, **B32** | 4,500 / 3,573 | 1,381 | **34.60** | 30.69% / 38.65% | 8,213 / 22,285 / **22,657** | 1,199 | **993** | 0 | **9.85** | PASS |
| **H02** `b-b16` | B, 150×30s, **B16** | 4,500 / 4,195 | 3,126 | **94.38** | 69.47% / 74.52% | 5,939 / 7,685 / 8,066 | 1,069 | **0** | 0 | 3.04 | PASS |
| **H02** `b-b08` | B, 150×30s, **B08** | 4,500 / 4,236 | 3,033 | 84.34 | 67.40% / 71.60% | 8,761 / 14,135 / 14,941 | 1,203 | **0** | 0 | 5.90 | PASS |
| **H03** `low-stock-100` | B, 200×30s, 库存=100 | 6,000 / 5,723 | **100** | 3.26 | 1.67% / 1.75% | 2,934 / 3,091 / 3,143 | 22 | **0** | **5,601** | 0.65 | PASS |
| **H03** `live-lookup-200` | B, 150×30s, 查单=200 | 4,500 / 3,700 | 1,807 | 52.16 | 40.16% / 48.84% | 3,609 / 16,990 / **17,337** | 578 | **1,315** | 0 | 4.59 | PASS |
| **H03** `cap-probe-10k` | B, 200×60s, 探针 12k/10k | 12,000 / 10,826 | 2,192 | 36.09 | 18.27% / 20.25% | 5,610 / 20,939 / **22,031** | 1,324 | **7,310** | 0 | 0.69 | PASS |
| **H04** `broker-pause-5s` | B, 100×30s, Broker 停 5.39s | 3,000 / 2,865 | 2,853 | 91.22 | 95.10% / 99.58% | 919 / 5,095 / 6,866 | 12 | **0** | 0 | 1.22 | PASS |
| **H05** `pure100-180s` | B, 100×180s 纯建单 | 18,000 / 17,770 | 17,643 | **97.46** | 98.02% / 99.29% | 965 / 2,764 / 7,498 | 127 | **0** | 0 | 0.86 | PASS |
| **H05** `mix100-180s` | B, 100×180s 混 60/20/20 | 18,000 / 17,752 | 8,553 | 47.27 | 47.52% / 48.18% | 1,419 / 11,872 / **17,797** | 2,050 | **7,149** | 0 | 0.86 | FAIL* |

> **注 1**：所有轮次 `other_errors = 0`（无 500/连接断开/未知错误），错误响应全部可精确归类为 `429 campaign_busy`、`503 admission_unavailable` 或 `sold_out`。
> **注 2**：`mix100-180s` 的 `ledger_ok=false` **并非账实错误**（库存状态守恒 `true`、库存流水守恒 `true`、迟到支付 `0`、自然到期 1,703/1,703 全部闭环），唯一异常项为 `CONFIRMED_ORDER_UNASSIGNED_TERMINAL_ACTION`（18 笔订单因 503/重投风暴确认延迟超出客户端实时查单窗口，未被压测端分配支付/取消动作，后续经自然到期安全收敛为 `CLOSED/RELEASED`）。
> **注 3**：`H03 live-lookup-200` 实时查单接口表现本身健康：共发出 2,058 次查询，全部返回 HTTP 200，最高 64 QPS，接口响应 `request_ms` P50/P95/P99 仅为 `79 / 407 / 656 ms`，但受 503/重投风暴拖累，`client_schedule_delay_ms` P99 被拉高至 `17,154.9 ms`；所有 1,807 笔订单均观测到可支付状态（`payable_observed=1807/1807`）。

---

## 4. A、B-only、B 三版本性能表现及差异根因分析

### 4.1 三版本同档位横向对比（150 QPS × 30s，Batch=32）

| 指标 | Benchmark A (`ea16206`) | Control B-only (`fdd42f7`) | Candidate B (`1943967`) | Candidate B 调优参照 (`Batch=16`) |
|---|---|---|---|---|
| 确认消费者有效线程 / 单活动并发上限 | 2 / 2 | 2 / 2 (`workers=2`) | **3 / 2** (`effectiveWorkers=3, perActivity=2`) | **3 / 2** |
| 含排空吞吐 (TPS) | **114.97** | 91.11 | **34.60** | **94.38** |
| 受理 / 计划（接纳率） | 3,774 / 4,500 (83.87%) | 2,877 / 4,500 (63.93%) | 1,381 / 4,500 (30.69%) | 3,126 / 4,500 (69.47%) |
| 建单 P50 / P95 / P99 (ms) | 3,353 / 4,352 / **4,584** | 3,582 / 7,199 / 7,644 | 8,213 / 22,285 / **22,657** | 5,939 / 7,685 / 8,066 |
| 排空时间 (s) | 2.42 | 1.29 | **9.85** | 3.04 |
| `confirm_transaction` / `commit` 次数 | 120 / 120 | 112 / 96 | 386 / 331 | 302 / 219 |
| 平均成单批量（`orders / commit`） | 31.45 单/批 | 29.97 单/批 | **4.17 单/批**（被重投/拆分打碎） | 14.27 单/批 |
| 单批事务 / 库存操作平均耗时 (ms) | 374.0 / 155.1 | 379.3 / 181.0 | 151.2 / 81.4 | 174.4 / 113.7 |
| **`confirm_activity_wait` 均值 (ms)** | **0.008 ms** | **0.033 ms** | **37.746 ms**（H01 最高 **95.05 ms**） | 59.573 ms |
| **`confirm_busy` 次数** | **0** | **0** | **23** | 1 |
| **`confirm_redeliveries` 条数** | **0** | **0** | **360** | 16 |
| **HTTP 503 (`admission_unavailable`)** | **0** | **0** | **993** | **0** |
| MySQL 全局行锁等待累计 (ms) | 82,455 | 78,508 | **108,696** | **55,091**（最低） |

### 4.2 三版本差异的精确归因（铁证链）

1. **A (`ea16206`) vs B-only (`fdd42f7`) —— Stage B 故障隔离成本可控且无 503**：
   - `B-only` 引入 Stage B 批次故障分类、二分拆分、死信台账与更严格的幂等校验后，消费者线程仍为 `workers=2`（与 `perActivity=2` 匹配），`confirm_activity_wait` 仅 `0.033 ms`，**0 次 `confirm_busy`、0 次重投、0 次 503**。
   - 在 150 QPS 下吞吐由 `114.97` 降至 `91.11` TPS（主因单批事务/库存持锁耗时由 `374/155 ms` 微增至 `379/181 ms` 以及部分事务回滚/拆分 `tx=112 vs commit=96`），P99 为 `7,644 ms`，排空反降至 `1.29 s`，整体表现平稳。
2. **B-only (`fdd42f7`) vs Candidate B (`1943967`) —— Stage E03 并发配置错配引发 503 雪崩**：
   - 从启动日志可直接读取生效参数：
     - `B-only`：`Starting CampaignConfirmation SimpleConsumer workers=2 pullSize=32 maxBatch=32 ...`
     - `Candidate B`：`configuredThreads=3 effectiveWorkers=3 perActivity=2 pullSize=32 maxBatch=32 ...`
   - **完整因果链（已在 100/150/200 QPS、H02、H03、H05 全场景交叉证实）**：
     ```text
     3 个确认线程同时 SimpleConsumer.receive(32) 拉取同一活动消息
         ↓
     2 个线程拿到单活动许可（perActivity=2）执行 Batch=32 事务（均值 340～380 ms）
         ↓
     第 3 个线程等待活动许可超过 AI_CAMPAIGN_CONFIRM_WAIT_MS=300 ms
         ↓
     触发 confirm_busy，整批最多 32 条消息未 ack 放弃处理（未主动缩减不可见时长）
         ↓
     该批消息在 RocketMQ Broker 静默不可见 15 秒（AI_CAMPAIGN_CONFIRM_INVISIBLE_SECONDS=15）
         ↓
     15 秒后触发重投风暴，同时 CampaignPressure 观测到 queueAge >= 15s → divisor=0 硬暂停准入
         ↓
     网关/活动接口爆发大面积 HTTP 503，建单 P99 飙升至 9～22.7 秒
     ```
   - **反证闭环**：
     - 全量 19 轮 Benchmark A 与 Control B-only（含 100/150/200 QPS）中，`confirm_activity_wait` 恒为 `0.005～0.033 ms`，`confirm_busy=0`、`confirm_redeliveries=0`、`503=0`；
     - 在 Candidate B 上仅将 `maxBatch` 从 `32` 降至 `16`（H02 `b-b16`），使单批事务耗时 `txMs` 降至 `174.4 ms < 300 ms`，`confirm_busy` 立即由 `23` 锐减至 `1`，**`503` 从 `993` 骤降至 `0`**，吞吐暴涨 **2.73×**（`34.60 → 94.38` TPS），行锁等待腰斩（`108.7s → 55.1s`）。
3. **无 503 时的稳态表现对比**：在未触发 `confirm_busy` 的 100 QPS 轮次（如 `100-BA-02-b`、`100-AB-03-b`、`100-obs-locks`、`pure100-180s`）中，Candidate B 吞吐达 `93.35～97.46` TPS、P99 `1,950～2,794 ms`、排空 `0.78～0.86 s`，与 Benchmark A（`92.45～93.78` TPS）持平甚至略优，且具备 Stage D 恢复扫描优势。这说明 **Candidate B 的主架构并无根本性吞吐倒退，核心症结在于 E03 线程数与单活动许可错配**。

---

## 5. MySQL 锁竞争、Redis 内存、MQ 积压、Outbox 积压及恢复能力

### 5.1 MySQL 锁竞争对象定位（H05 `locks.json` 采样实证）

> **采样口径透明声明**：在 H01-obs 与 H02 的 30 秒短轮次中，`Sample-DbLocksAndOutbox.py`（90s 采样窗）因与 `Invoke-LoadTestRound.ps1` 并发启动，而后者内部先执行约 90～100 秒的 `preflight`，导致短轮次 `locks.json` 的采样窗口在发压开始前结束（`sampledWaitObservations=0`）。因此短轮次仅引用 `round.json` 中的 `mysql_global_row_lock_wait_ms`；表级/索引级锁等待定位严格以覆盖完整发压期的 H05 采样（`pure100-180s` 240s / 160 ticks、`mix100-180s` 1200s / 809 ticks）为依据（记为脚本协同缺陷 **N-04**）。

#### H05 真实锁等待表/索引分布

| 场景 | 全局行锁等待增量 | 采样命中数 | 排名 #1 热点对象 | 排名 #2 热点对象 | 次级热点对象 |
|---|---|---|---|---|---|
| **`pure100-180s`**（纯建单 17,643 单） | 2,946 次 / `74,760 ms`（全轮 `round.json` 含准备/收尾 `801,196 ms`） | 33 | `campaign_queue_bucket[PRIMARY]`：17 次，max `806 ms`，sum `832 ms`（T1↔T1 9 次、T2↔T1 7 次） | `campaign[PRIMARY]`：14 次，max `956 ms`，sum `4,678 ms`（T2 扣减↔扣减/释桶） | `campaign_projection_task[ix_projection_age]` 1 次（585ms）；`outbox_event` 1 次 |
| **`mix100-180s`**（混合 8,553 单：5,120 付 / 1,712 取消 / 1,703 过期） | 10,069 次 / `565,350 ms` | **440** | **`campaign_queue_bucket[PRIMARY]`**：**237 次**（另 `campaign_admission_control[PRIMARY]` 5 次），max `1,040 ms`，sum `80,753 ms` | **`campaign[PRIMARY]`**：**169 次**，max `1,217 ms`，**sum `93,074 ms`**（总等待时长第一！） | **`outbox_event`（多库索引）**：**26 次**，max `992 ms`，sum `13,287 ms`；`campaign_user_quota[PRIMARY]` 仅 1 次（427ms） |

**锁等待阶段剖析（`mix100-180s` 440 次观测）**：
1. **`campaign_queue_bucket[PRIMARY]`（237 次，按命中次数第一）**：`T1_BUCKET_RESERVE ← T1_BUCKET_RESERVE`（135 次）+ `T1_BUCKET_RESERVE ← T2_BUCKET_RELEASE`（79 次）+ `T2_BUCKET_RELEASE ← T1_BUCKET_RESERVE`（20 次），证实 V9.1 线索 A——16 个队列桶在 T1 受理与 T2 批量释放间存在显著行锁交叉。
2. **`campaign[PRIMARY]`（169 次，按累计等待时间第一：`93,074 ms`）**：混合场景下除 `T2_STOCK_DEDUCT ↔ T2_STOCK_DEDUCT/BUCKET_RELEASE`（49 次）外，**取消与自然到期触发的 `TERMINAL_RELEASE ← T2_STOCK_DEDUCT`（58 次）和 `TERMINAL_RELEASE ← TERMINAL_RELEASE`（53 次）占库存行锁冲突的 66%**！并发释放在混合场景下显著放大了单活动库存行热点。
3. **`outbox_event`（26 次，`13,287 ms`）**：主要集中在 `ai_order_db.outbox_event`（`ix_class_lease` 10 次、`ix_class_ready` 6 次、`ix_ready` 4 次）与 `ai_campaign_db.outbox_event`（5 次）。
4. **`campaign_user_quota[PRIMARY]`（1 次）**：多用户离散压测下并非主瓶颈。

### 5.2 Redis 内存估算、容量护栏与持久化策略

- **实例隔离与持久化**：每轮 `preflight` 核验 `campaign-redis` 均启用 `appendonly=yes` + `maxmemory_policy=noeviction`，与通用缓存 `redis` 物理隔离；G03 `Test-Trade` 与 H04 `EntryReplayAndRedisRecoveryTest` 验证了 `campaign-redis` 宕机/清空后从 MySQL 账本重建及 epoch 围栏防串扰。
- **容量预算模型与 D03 护栏实证（`budget.json`）**：

| 场景 | 计划单量 / 峰值预占 | 稳态内存 / 重建峰值内存 | 安全上限 | 恢复扫描需求 / 上限 | 预算判定 |
|---|---|---|---|---|---|
| `pure100-180s` (100×180s 纯) | 18,000 / 18,000 | 23.72 / 31.45 MB | 435.2 MB | 160.0 / 512 QPS | **PASS** |
| `mix100-180s` (100×180s 混) | 18,000 / 5,040 | 23.72 / 31.45 MB | 435.2 MB | 116.8 / 512 QPS | **PASS** |
| `mix150-plan` (150×1800s 混) | 270,000 / 37,800 | 131.87 / 247.74 MB | 435.2 MB | 276.0 / 512 QPS | **PASS** |
| **`pure150-plan` (150×1800s 纯)** | 270,000 / 135,000 | 131.87 / 247.74 MB | 435.2 MB | **600.0 > 512 QPS** | **REJECTED (`RECOVERY_SCAN_CAPACITY_EXCEEDED`)** |

- `pure150-plan` 的拒绝对外留证（`E:\lc92\results\h05\pure150-plan\budget.json`）证明：**`150 QPS × 30 分钟` 纯建单场景下，首次绑定需求 150 QPS + 已绑定重检需求 450 QPS = 600 QPS，超过恢复扫描上限 512 QPS**，预算护栏按设计严格拒绝放行。
- **默认 10,000 持单护栏实测说明（`H03 cap-probe-10k`）**：在 `200 QPS × 60s`（计划 12,000 vs 上限 10,000）测试中，由于 Candidate B 爆发 `confirm_busy`（14 次 / 373 条重投）引发 `7,310` 次 503，总成交停留在 `2,192` 单，**未能真正触达 10,000 持单边界**，因此 10,000 在途持单的真实触发行为需在修复 503 退化后复测。

### 5.3 MQ 积压、Broker 故障恢复与 F01～F10 故障注入能力

1. **Broker 5 秒短停恢复（`H04 broker-pause-5s`，100 QPS × 30s）**：
   - 实际停顿 `5.39 s`，恢复后 `5.36 s` 重新进入健康态；期间 `confirm_outbox_backlog_peak` 积压至 `279` 条（`oldest_ms_peak=6,440 ms`），触发 2 次 `confirm_busy` / 64 条重投，但 **全程 `503=0`**，吞吐仍达 `91.22` TPS，P99 `6,866 ms`，排空仅 `1.22 s`，2,853 笔受理订单 100% 成单且账实守恒。
2. **F01～F10 全量自动故障注入回归（真实 Docker MySQL 8.0 + `campaign-redis`，`h04/f01-f10/maven-f01-f10.log`）**：**13 个测试类、53/53 用例全部通过（0 失败、0 跳过）**，涵盖：
   - **F01～F03（批次拆分与毒消息隔离）**：`CampaignConfirmationFaultIsolationTest`（17/17 PASS），验证单批含首/中/尾异常、毒消息格式错误、非法语义时二分拆分、正常子批继续批量提交、毒消息落库隔离表并 ack。
   - **F04～F05（真进程强杀 `Process.destroyForcibly()`）**：`FaultInjectionHarnessTest`（4/4 PASS），验证 MySQL commit 前强杀（事务回滚、重投成功）与 commit 后/ack 前强杀（`consumed_event` 幂等去重、零重复扣库/零重复 Outbox）。
   - **F06～F07（Redis 重启/重建与 epoch 围栏）**：`EntryReplayAndRedisRecoveryTest`（3/3 PASS）。
   - **F08（Stage D 恢复扫描分层与 `batch-lookup-v2`）**：`ReservationRecoveryStageDTest`（6/6 PASS）、`CampaignOrdersBatchV2ProtocolTest`（3/3 PASS）、`OrderBatchLookupV2Test`（2/2 PASS）。
   - **F09～F10（支付并发/迟到付款/配置与事件交错）**：`PaymentAndCloseF09Test`（2/2）、`PaymentConcurrencyTest`（6/6）、`StageEConfigAndF10InterleavingTest`（2/2）、`ReconciliationStageETest`（3/3）、`LocalEventsBatchClaimTest`（3/3）、`OutboxMetricsStageETest`（1/1）、`PurchaseTimelineObservabilityTest`（1/1）。

### 5.4 Outbox 积压剖析与 Stage D 恢复扫描实证

#### (1) Stage D 恢复扫描彻底消除 V9.1 `orderAge=35s` 暂停
- 在 `pure100-180s`（17,643 单持续累积未支付预占）的 160 次采样中，未绑定预占峰值 `max_unbound = 451`，**最老未绑定时长 `max_oldest_unbound_s = 4.0 s`**（远低于 30s 告警阈值，对比 V9.1 的 35s 改善近 9 倍）。
- 在 `mix100-180s`（8,553 单并发混合交易 + 503 抖动）的 809 次采样中，`max_unbound = 394`，**`max_oldest_unbound_s` 同样稳定在 `4.0 s`**。

#### (2) 混合负载 Outbox 积压直接坐实 P1-07 队头阻塞与单发送器瓶颈（`mix100-180s/locks.json`）

| 服务 / Topic | 待发峰值 (`duePending`) | 最大并发发送中 (`sending`) | 失败数 (`failed`) | 最大滞留时长 (`oldestDuePendingSec`) | 瓶颈诊断 |
|---|---|---|---|---|---|
| `order/ai-order-expire` | **6,454** | 4 | 0 | **344 s** | 建单即写延迟过期事件，大量挤占 Order 的 CORE 发送槽 |
| `order/ai-order-paid` | **3,924** | 4 | 0 | **344 s** | **与 `ai-order-expire` 共享 Order CORE 槽，被严重队头阻塞（相同 344s 滞留！）** |
| `pay/ai-payment-confirmed` | **3,811** | **1** | 0 | **330 s** | **Pay 服务 Outbox 仅 1 个并发发送槽，支付确认事件严重积压** |
| `order/ai-payment-close-requested` | **1,670** | 4 | 0 | **344 s** | 同受 Order CORE 槽阻塞 |
| `pay/ai-payment-closed` | **1,613** | **1** | 0 | **329 s** | 同受 Pay 单发送槽限制 |
| `order/ai-order-closed` | **1,412** | 3 | 0 | **341 s** | 同受 Order CORE 槽阻塞 |
| `creation/ai-credit-granted` | **1,342** | **1** | 0 | **101 s** | **Creation 服务 Outbox 仅 1 个并发发送槽，算力发放回执积压** |
| `campaign/ai-order-create` | 31 | 32 | 0 | **0 s** | Campaign Outbox 批量发送充足，无积压 |
| `campaign/ai-campaign-confirm` | 16 | 50 | 0 | **0 s** | Campaign Outbox 批量发送充足，无积压 |

上述 Outbox 滞留曲线与 `mix100-180s` 的端到端履约分位（5,120 笔有效支付样本，100% 最终到账）完全吻合：
- **`paid_to_sell_ms`（支付 → 库存转 SOLD）**：P50 = `131,591 ms` / P95 = `239,734 ms` / **P99 = `245,466 ms`（245.5 s）**
- **`paid_to_grant_ms`（支付 → 算力到账）**：P50 = `269,431 ms` / P95 = `336,452 ms` / **P99 = `343,346 ms`（343.3 s，超出 3s SLO 114 倍）**
- **`paid_to_fulfilled_ms`（支付 → 订单履约完成）**：P50 = `341,494 ms` / P95 = `345,379 ms` / **P99 = `346,408 ms`（346.4 s）**

#### (3) F13 观测开关与对账任务开销对照（100 QPS × 30s）
- 仅开启外部 `Sample-DbLocksAndOutbox.py`（`100-obs-locks`）：吞吐 `93.35` TPS，P99 `1,950 ms`，排空 `0.78 s`，行锁 `39,738 ms`，**几乎无性能影响**。
- 叠加开启 `AI_RECONCILIATION_ENABLED=true`（`100-obs-locks-recon`）：吞吐骤降至 **`58.06` TPS（-37.8%）**，P99 升至 **`7,218 ms`（3.7×）**，排空暴增至 **`10.97 s`（14.1×）**，行锁等待翻倍至 `78,522 ms`。**结论**：在线秒杀主库严禁在高峰期开启全量同步对账，应保持默认关闭或迁至从库/离峰窗口执行。

---

## 6. 核账结果（超卖、重复扣款、重复履约、丢单、账实一致性）

**在全部已执行的 37 轮真实压测（含 503 风暴、Broker 5s 短停、少库存高竞争、17,643 单纯建单长稳、8,553 单混合长稳）及 53 项故障注入测试中，核心账务零差错：**

| 核账维度 | 实测结果 | 覆盖范围与核心数据 |
|---|---|---|
| **超卖** | **0 笔** | 全部 37 轮 `remaining >= 0`；`H03 low-stock-100` 5,723 次实发抢 100 件库存，精确成交 `100` 单，`remaining=0`，`sold_out=5,601` |
| **丢单 / 未收敛意图** | **0 笔** | 全部 37 轮 `accepted == orders_confirmed` 且 `unresolved_intents == 0` |
| **库存状态守恒** (`total = remaining + reserved + sold`) | **100% 守恒（37/37）** | `mix100-180s`：`total=18,000`，`remaining=12,880`，`reserved=0`，`sold=5,120`（`12,880 + 0 + 5,120 = 18,000`） |
| **库存流水守恒** (`reserve = reserved + sold + released`) | **100% 守恒（37/37）** | `mix100-180s`：`reserve_flows=8,553` = `reserved(0) + sell_flows(5,120) + release_flows(3,433)` |
| **重复扣款 / 关单后迟到付款** | **0 笔** | `mix100-180s` `late_payment_after_close_count = 0`；H04 `PaymentConcurrencyTest`（6/6）与 `PaymentAndCloseF09Test`（2/2）全过 |
| **重复履约 / 漏发算力** | **0 笔** | `mix100-180s` 5,120 笔已支付订单全部发放且履约完成（`paid_and_granted=5,120`，`paid_ungranted=0`，`paid_unfulfilled=0`） |
| **自然到期闭环** | **100% 收敛** | `mix100-180s` 分配自然到期 1,703 单，960s 观察窗内 `closed_released=1,703`，`still_pending=0`，`unexpected_count=0` |
| **账务一致性例外说明** | **1 项测试覆盖告警（非资损）** | `mix100-180s` 中 18 笔订单（占 8,553 单的 `0.21%`）因 503/重投风暴确认延迟超出压测客户端实时查单分配窗，触发 `CONFIRMED_ORDER_UNASSIGNED_TERMINAL_ACTION`；该 18 单随后均已正常自然过期并释放库存（`1,712 取消 + 1,703 到期 + 18 未分配到期 = 3,433 release_flows`），账实完全闭合 |

---

## 7. 推荐批量参数、稳定吞吐上限及当前性能瓶颈

### 7.1 推荐批量参数（基于 H02 实测矩阵）

| 场景 | 推荐批量上限 (`AI_CAMPAIGN_CONFIRM_BATCH_SIZE`) | 实测依据 |
|---|---|---|
| **当前冻结版 `1943967`（未修 `threads=3 > perActivity=2` 前）** | **16**（严禁使用 32） | 150 QPS 下 `Batch=16` 达到最优平衡：**`94.38` TPS、`503=0`、P99 `8,066 ms`、行锁等待最低（`55,091 ms`）**；`Batch=32` 暴跌至 `34.60` TPS 且爆发 `993` 次 503；`Batch=8` 虽 `503=0` 但事务增至 511 次，吞吐回落至 `84.34` TPS、P99 恶化至 `14,941 ms` |
| **修复 `threads <= perActivity` 并调整不可见退避后** | **建议在 `16～32` 间重新寻优**（参考 A@32 达 `114.97` TPS / P99 `4,584 ms` / `503=0`） | 消除第 3 线程许可饿死后，大批量减少每单事务与行锁均摊成本的优势将重新释放 |

### 7.2 当前稳定吞吐上限（单机 Docker Profile L，16 vCPU / 15.32 GiB）

- **纯建单稳态上限**：
  - Benchmark A（`ea16206`，Batch=32）：**`90～94` TPS**（100 QPS 零 503 稳态，P99 `2.1～3.8s`），短时峰值可达 **`114.97` TPS**（150 QPS H02）。
  - Candidate B（`1943967`，当前默认 Batch=32）：**不可作为生产稳态基线**——即使在 100 QPS 下仍有约 1/3 轮次爆发 503，150/200 QPS 100% 爆发 503；在 `Batch=16` 或未触发 503 轮次下，纯建单稳态能力为 **`93～97` TPS**（`pure100-180s` 实测 `97.46` TPS）。
- **全链路混合交付上限（60% 支付 / 20% 取消 / 20% 到期）**：
  - **受 Outbox 严重限制，当前远低于 100 QPS**：100 QPS 混合仅 180 秒（8,553 单 / 5,120 笔支付）即导致履约 P99 飙升至 **343.35 秒**。按 Outbox 单发送器与 `order` 共享 CORE 槽的实际排空速率推算，**在修复 Pay/Order/Creation Outbox 瓶颈前，满足 3 秒履约 SLO 的混合交付上限不足 15～20 QPS**。

### 7.3 当前 Top 4 性能瓶颈（按严重度排序）

1. **[P0] 确认消费者线程数与单活动并发许可错配（`threads=3 > perActivity=2`）**：导致 `confirm_busy` → 15s 静默重投 → `CampaignPressure` 硬暂停 503 风暴。
2. **[P0] 支付/订单/算力三级 Outbox 发送能力不足与队头阻塞**：`pay`、`creation` 仅 1 个 Outbox 发送槽；`order` 的 `ai-order-expire` 与 `ai-order-paid`/`ai-order-closed` 共享 CORE 发送槽（`sending_max=4`），直接导致混合负载履约 P99 达 343s。
3. **[P1] MySQL 单活动双热点行锁竞争**：纯建单阶段热点在 `campaign_queue_bucket[PRIMARY]`（T1 占桶↔T2 释桶）与 `campaign[PRIMARY]`（T2 扣减）；混合阶段并发取消/到期使 `campaign[PRIMARY]` 的 `TERMINAL_RELEASE ↔ T2_STOCK_DEDUCT/TERMINAL_RELEASE` 成为最大累计锁等待来源（`93,074 ms`）。
4. **[P1] 后台同步对账任务资源争抢**：在主库高峰期开启 `AI_RECONCILIATION_ENABLED=true` 使吞吐下降 38%、排空扩大 14 倍。

---

## 8. 逐项对照 `v91-issues-summary.md` 验收矩阵

| 原问题编号 | 原始问题摘要 | V9.2 验收状态 | 实测证据与说明 |
|---|---|---|---|
| **P0-01** | 批量消息和批量事务绑定过紧，单条异常拖垮整批 | **已解决** | H04 `CampaignConfirmationFaultIsolationTest`（17/17 PASS）证实异常子批自动拆分，正常订单继续批量提交；`B-only` 在 150 QPS 下无 503 |
| **P0-02** | 缺少批次失败后的二分拆分与异常分类隔离策略 | **已解决** | 同上（`maxSplitDepth=5`, `retryBatch=4`）；业务拒绝、临时异常、永久错误分类隔离及确认异常表已落库验证 |
| **P0-03** | 消费端故障分类和毒消息主动隔离不足 | **已解决** | G03 `verifiedDeadLetterReplayRetainsTheOriginalEnvelope` + H04 `CampaignConfirmationFaultIsolationTest` 验证毒消息解析失败落库隔离并 ack，死信保留原信封可重放 |
| **P0-04** | 提交前后宕机语义缺乏进程级故障注入验证 | **已解决** | H04 `FaultInjectionHarnessTest`（4/4 PASS）执行真实 OS `Process.destroyForcibly()` 强杀（commit 前/commit 后 ack 前），零重复扣库、零重复 Outbox |
| **P1-01** | Redis/MySQL/MQ 权威边界与微批契约需明确 | **已解决** | V9.2 规格与故障矩阵已补齐，全量 37 轮压测 + 53 项故障测试 100% 满足 MySQL 最终库存/流水守恒 |
| **P1-02** | 入口 Redis 预扣与 MySQL T1 间非原子补偿需运行态验证 | **部分解决** | G03 Redis 故障恢复、H04 `EntryReplayAndRedisRecoveryTest`（3/3 PASS）已通过；跨多实例同时接管与真实网络分区尚未在多节点集群实测 |
| **P1-03** | T2 批量事务持锁范围较大，需定位具体锁等待对象 | **部分解决** | 已通过 H05 `locks.json` 精确定位前两大热点为 `campaign_queue_bucket[PRIMARY]`（237 次）与 `campaign[PRIMARY]`（169 次 / 93.1s），但 T2 持锁结构与并发释放竞争本身尚未拆解优化 |
| **P1-04** | 批量大小 32 尚未系统性寻优 | **部分解决** | H02 已完成 150 QPS 下 `32/16/8` 对比并证实现行配置下 `16` 显著优于 `32`（`94.38` vs `34.60` TPS，503 `0` vs `993`）；`4/1/24/64` 与修复 503 后的完整复测尚未执行 |
| **P1-05** | 已绑定订单重复进入恢复扫描放大后台压力 | **已解决** | Stage D 新增 `40-reservation-recovery-kind-index.sql` 分层与 `batch-lookup-v2`；`pure100-180s`（17,643 单）与 `mix100-180s`（8,553 单）全程 `max_oldest_unbound_s = 4.0s`（对比 V9.1 35s），H04 `ReservationRecoveryStageDTest` 6/6 PASS |
| **P1-06** | 后台恢复扫描缺少长期容量模型与预算护栏 | **已解决** | 新增容量预算计算器并经 `H05 pure150-plan` 实证拦截（`600.0 > 512 QPS` 拒绝放行）与 `mix150-plan` 通过（`276.0 <= 512 QPS`） |
| **P1-07** | 建单吞吐不等于全链路交付吞吐（支付→履约队头阻塞） | **未解决（根因已实证）** | `mix100-180s`（5,120 支付）首次以大样本坐实：`paid_to_grant` P99 = **343.35s**（SLO ≤3s）；`locks.json` 证实 `order/ai-order-expire`（6,454）阻塞 `order/ai-order-paid`（3,924，344s）且 `pay`/`creation` 仅单 Outbox 发送槽 |
| **P1-08** | 支付、库存售出、算力发放最终一致与对账闭环 | **部分解决** | 幂等/补偿/无重复履约已由 `mix100-180s`（5,120/5,120 全到账、0 迟到付款）和 H04 F09/F10（13/13 PASS）证实；但 F13 实测证明主库开启 `AI_RECONCILIATION_ENABLED=true` 会使吞吐掉 38%，缺乏只读从库/低影响对账方案 |
| **P1-09** | 压测配置与生产示例配置差异大，缺乏生产配置基线 | **未验证** | 按批准方案 A，H06 Profile P（生产镜像 + 发布配置压测）与多实例扩容测试未执行 |
| **P1-10** | 双 Redis 实例隔离的故障场景验证不足 | **部分解决** | G03 `Test-Trade`（Redis 故障恢复）与 H04 `EntryReplayAndRedisRecoveryTest`（3/3 PASS）已验证重建与 epoch 隔离；高延迟、网络分区、内存打满及双 Redis 同故障未做混沌实测 |
| **P1-11** | V9.1 压测仅覆盖 30s 正常路径，缺少混合/长稳/边界/故障 | **部分解决** | 已大幅补齐：少库存 100/5723、实时查单 200 QPS、Broker 5s 短停、F01～F10 全量故障注入（53/53）、180s 纯建单与混合长稳（5,120 支付 + 1,712 取消 + 1,703 自然到期）；但 30 分钟实跑、多活动并发、10k 容量上限实际触达、Profile P 未执行 |
| **P1-12** | 批次耗时指标易误读为单订单耗时，缺乏锁对象归因 | **已解决** | `round.json` 已拆出 `confirm_transaction`/`confirm_commit`/`confirm_activity_wait`/`confirm_busy`/`confirm_redeliveries` 与 `Sample-DbLocksAndOutbox.py` 表级/索引级锁归因（仅需修 N-04 短轮次采样起止对齐） |
| **P2-01** | `confirmBatch` 与 `confirm` 两条路径行为分叉风险 | **未验证** | 属于代码重构维护项；本次通过 17 项隔离测试未发现双路径账务不一致，但未做静态架构评审重构 |
| **P2-02** | 批量事务专门故障单测覆盖不足 | **已解决** | H04 新增并全通过 53 项独立 MySQL/Redis 故障测试（覆盖首/中/尾异常、毒消息、重投、同用户、商品版本变更、进程强杀等） |

---

## 9. 新发现的问题、严重程度、复现方式及修复建议

| 编号 | 严重程度 | 问题描述 | 复现方式与实测证据 | 修复建议 |
|---|---|---|---|---|
| **N-01** | **P0（上线阻断）** | **Candidate B (`1943967`) 确认线程数大于单活动许可（`threads=3 > perActivity=2`）引发 `confirm_busy` → 15s 重投风暴 → 大面积 HTTP 503** | 使用 `candidate-b` 默认配置执行 H01 100/150/200 QPS、H02 `b-b32`、H03 `live-lookup-200`/`cap-probe-10k`、H05 `mix100-180s` 稳定复现；`100-AB-05-b`（503=1,115）、`150-AB-01-b`（503=340）、`200-AB-01-b`（503=698）、`b-b32`（503=993）、`mix100-180s`（503=7,149）；A 与 B-only 全程 0 次 503 | 1. 强制约束单活动默认 `AI_MQ_THREADS_CAMPAIGN_CONFIRM <= AI_CAMPAIGN_CONFIRM_PER_ACTIVITY`（例如均设为 `2`）；<br>2. 或改在 `SimpleConsumer.receive()` **之前**先获取活动并发许可，避免拉出消息后因拿不到许可被迫整批丢弃；<br>3. 若仍发生 `confirm_busy`，调用 `changeInvisibleDuration(msg, 1s)` 缩短重投等待，严禁让整批静默不可见 15s 触发 `CampaignPressure` 硬暂停 |
| **N-02** | **P1（高，启动可靠性）** | **`campaign-1` 冷启动注册 RocketMQ `SimpleConsumer` 2s `DEADLINE_EXCEEDED` 无重试直接崩溃** | G03 Attempt 1（`g03-attempt1-startup-timeout`）在 Docker 冷启时复现：`RocketTransport.simpleSubscribe:124` 报 `DEADLINE_EXCEEDED: deadline exceeded after 1.969563381s [waiting_for_connection]` 后进程退出 | 为 `RocketTransport.simpleSubscribe` 增加带退避的启动重试机制（如重试 5 次、总窗口 ≥15s）并将首次建连超时从 2s 放宽至 5～10s，避免依赖组件冷启抖动导致容器 CrashLoop |
| **N-03** | **P2（中，测试编排缺陷）** | **`compose.isolated-smoke.yaml` 未覆盖 `AI_DIRECT_PUBLISH_ENABLED=false`，导致标准 G03 `Test-Trade.ps1:412` 必败** | 按手册原样执行 G03（Attempt 2，`g03-attempt2-direct-publish-200`），因 `compose.yaml:364` 默认 `AI_DIRECT_PUBLISH_ENABLED=true`，`POST assets/.../sharing/publish` 返回 HTTP `200` 而非 `409` | 在 `deploy/ai/compose.isolated-smoke.yaml`（或 `New-IsolatedQaTarget.ps1` G03 模板）中显式固定 `AI_DIRECT_PUBLISH_ENABLED=false`，保证 G03 开箱即过 |
| **N-04** | **P2（中，观测脚本协同缺陷）** | **短轮次压测并发启动 `Sample-DbLocksAndOutbox.py` 时，90s 采样窗在 `Invoke-LoadTestRound.ps1` 内部 `preflight`（~95s）期间提前结束** | H01-obs 与 H02（30s 发压）并发起 90s 采样时，`locks.json` 全部记录 `sampledWaitObservations=0`；延长采样至 240s/1200s（H05）才成功覆盖发压期 | 将 `Sample-DbLocksAndOutbox.py` 集成进 `Invoke-LoadTestRound.ps1`，在 `preflight` 完成、正式发压启动前 2 秒自动拉起，并在排空结束后自动停止 |
| **N-05** | **P3（低，校验脚本缺陷）** | **`Verify-ReleaseArtifacts.py` 对 `application.yml`/`.lua` 按原始字节哈希，跨 LF/CRLF 检出产生假阳性 `classes_sha256` 差异** | 按手册 `git clone -c core.autocrlf=false` 检出构建 `candidate-b` 时，7 个服务 JAR 的 `classes_sha256` 与 CRLF 构建的 G02 手册摘要不一致；归一化行尾后 10/10 比特级一致 | 在 `Verify-ReleaseArtifacts.py` 计算文本资源文件（`.yml`/`.yaml`/`.properties`/`.lua`/`.xml`/`.sql`）摘要前统一规范化 `\r\n -> \n`，或在仓库根目录固化 `.gitattributes` 统一 `text eol=lf` |
| **N-06** | **P1（高，架构扩展限制）** | **Pay 与 Creation 服务 Outbox 仅单发送槽（`sending_max=1`），且 Order 的 `ai-order-expire` 与 `ai-order-paid` 共享 CORE 槽** | H05 `mix100-180s`（100 QPS × 180s 混合）必现：`pay/ai-payment-confirmed` 积压 3,811（330s）、`order/ai-order-expire` 6,454 & `order/ai-order-paid` 3,924（344s）、`creation/ai-credit-granted` 1,342（101s），履约 P99=343.35s | 1. 将 `ai-order-expire` 从 Order 的 `CORE` 发送槽拆离至独立低优/延迟槽（或批量发送）；<br>2. 提升 `pay` 与 `creation` 服务的 Outbox 并发发送槽及批量发布能力；<br>3. 对混合场景 `campaign[PRIMARY]` 并发释放增加批量合并释放，缓解与 T2 扣减的库存行锁互锁 |

---

## 10. 最终上线结论与复测准入条件

### 10.1 明确结论：**不具备上线条件（NO-GO，退回 I 阶段修补）**

尽管 Candidate B（`1943967`）在**账务正确性（零超卖、零丢单、零重复履约、100% 库存状态与流水守恒）**、**Stage B 批次故障隔离/真进程强杀（F01～F10 53/53 PASS）**及**Stage D 恢复扫描优化（未绑定滞留从 35s 降至 4s）**上取得了实质性进展，但基于以下四条硬阻断事实，**当前版本不可上线**：

1. **H01 正式门禁未通过（`FAIL_CORRECTNESS_OR_503`）**：由于 `AI_MQ_THREADS_CAMPAIGN_CONFIRM=3 > AI_CAMPAIGN_CONFIRM_PER_ACTIVITY=2`（**N-01**），Candidate B 在 100/150/200 QPS、H02、H03、H05 全线爆发大面积 HTTP 503（对照组 A 与 B-only 全程 0 次 503），属于严重的 V9.2 稳定性退化。
2. **H05 混合履约 SLO 严重不达标**：5,120 笔真实支付样本下 `paid_to_grant` P99 达 **343.35 秒**（超过 3 秒 SLO 114 倍），三级 Outbox 积压（**N-06** / **P1-07**）使系统在高并发支付场景下无法及时交付算力。
3. **启动可靠性隐患**：`campaign-1` 存在冷启动 2 秒 `DEADLINE_EXCEEDED` 无重试直接崩溃问题（**N-02**）。
4. **准上线长稳与生产配置未完成验证**：受方案 A 裁剪与上述 P0 缺陷阻断，H01 150/200 QPS 正式配对、H03 10,000 持单实际触达、H05 30 分钟实跑及 H06 Profile P（生产镜像与配置）均未执行。

### 10.2 退回修补后的建议复测准入清单

1. **必改 P0**：修复 **N-01**（`threads <= perActivity` 或先拿许可再拉消息 + busy 短退避）与 **N-06**（隔离 `ai-order-expire` 与 `ai-order-paid` 发送槽、扩容 `pay`/`creation` Outbox 并发发送）。
2. **必改 P1/P2**：修复 **N-02**（RocketMQ 启动建连重试）、**N-03**（G03 `AI_DIRECT_PUBLISH_ENABLED=false`）、**N-04**（锁采样时机绑定发压窗）。
3. **回归复验门禁**：
   - 重跑 G03 全量冒烟并获得新版本有效回执；
   - 补齐 H01 100/150/200 QPS 正式配对（要求 `b_admission_503_total == 0`、`ledger_failures == 0`、无超出 A/A Q3 的吞吐/P99 退化）；
   - 重跑 H02 批量矩阵与 H03 10,000 容量保护（确认真正触达并拦在 10,000 上限）；
   - 重跑 H05 混合长稳（180s 快筛通过 `paid_to_grant` P99 ≤ 3s 后，再执行 30 分钟稳态压测）；
   - 执行 H06 Profile P 生产镜像与发布配置复验。

---

## 附录：原始证据目录与脱敏声明

- **原始证据保留位置**（本机未上传）：`E:\lc92\results\`
  - 宿主机与构建核验：`host-{g03,l,p}.json`、`tools-commit.txt`、`benchmark-a.json`、`control-b-only.json`、`candidate-b.json`
  - G03 冒烟：`g03/g03-receipt.json`、`g03-attempt1-startup-timeout/`、`g03-attempt2-direct-publish-200/`、`g03-attempt3.log`
  - H01：`h01/`（20 轮）、`h01-100-summary.json`、`h01-failed/100-BA-04-b-503/`、`h01-screen/`（4 轮）、`h01-obs/`（2 轮）
  - H02：`h02/{a-b32,bonly-b32,b-b32,b-b16,b-b08}/`
  - H03：`h03/{low-stock-100,live-lookup-200,cap-probe-10k}/`
  - H04：`h04/broker-pause-5s/`、`h04/f01-f10/maven-f01-f10.log`
  - H05：`h05/{pure150-plan,mix150-plan,pure100-180s,mix100-180s}/`
- **脱敏核查声明**：本报告不包含任何数据库密码、Redis 密码、JWT 密钥、支付渠道私钥、Token、`private.env` 原文、完整渲染 Compose 配置或原始敏感日志；全部数据均取自脱敏后的结构化 JSON 统计与受控日志摘要。所有冻结代码仓（`E:\lc92\tools`、`benchmark-a`、`control-b-only`、`candidate-b`）全程保持只读未修改。
