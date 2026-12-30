# V9.2 F13：多版本构建、批量档位切换与观测开销对照手册

> 对应任务：`F13`（执行计划 F 阶段，支撑独立测试人员在 H01～H06 阶段按单变量原则构建、切换和复现）。  
> **严格红线**：A～G 阶段不执行带压测试；普通候选构建与故障注入测试构建严格分离；**禁止以关闭任何正确性保护（消费去重、围栏、严格落盘、异常隔离、跨系统关联校验）作为提速选项**。

---

## 1. 四个对照版本与制品定位表

| 版本代号 | 定位与用途 | 对应 Git 提交 | 数据库迁移范围 | 发布包要求 |
|---|---|---|---|---|
| **Benchmark A（基准 A）** | V9.1 重建基线（H01 A/A 与正式 AB/BA 对照基准） | `ea16206`（见 [v92-a01-baseline.md](v92-a01-baseline.md)） | `01..38` + `local-offers.sql` | 干净 worktree 构建，零新增 V9.2 逻辑 |
| **Control B-only（仅 B 阶段故障隔离对照）** | H02 快筛对照：仅含 B01～B05 微批确认隔离（不含 C/D/E 改动） | `fdd42f7`（Stage B 完成点）* | `01..39` + `local-offers.sql` | 普通 release JAR（零故障注入类） |
| **Candidate B（完整候选版）** | H01/H02/H03/H05/H06 正式候选：含阶段 A～F 及 9 项评审修补（P0/P1/P2） | 阶段 G 冻结推送提交（当前包含 `d42265c` 及 F 阶段提交） | `01..41` + `local-offers.sql` | 普通 release JAR（零故障注入类） |
| **Fault-Test Build（专用故障注入测试）** | 仅用于 H04 / F02 真实 OS 强杀重启演练，**禁止用于性能对照** | 同 Candidate B，但通过 Maven test classpath 运行 `IsolatedFaultWorkerMain` / `FaultInjectionHarnessTest` | `01..41` + `local-offers.sql` | 仅存在于 `src/test/java`，**永不打入 `mvn package` 发布 JAR** |

> \* **关于 Control B-only 的透明说明**：提交 `fdd42f7` 为 B01～B05 原提交；在 Pre-F 评审修补（`d42265c`）中修正了单条 SQL 1062 异常触发父子批重叠误停拆（#1）、单句柄 MQ 续期（#5）与合并异常查询（#8）。若 H02 需要在 B-only 对照中测单条 SQL 1062 的第 1 位置拆分，可基于 `fdd42f7` 单独对照并在报告中注明是否叠加 `d42265c`，或在正式组合 Candidate B 上执行完整 H02 矩阵。

---

## 2. 干净 Worktree 构建与制品字节码 / 内嵌依赖核验

> **构建命令红线（Pre-H 修正）**：`mvn -pl lingcanvas-ai -am package -DskipTests` 仅构建聚合 POM，在干净目录产出 **0 个 JAR**，且在旧工作区会残留陈旧的 Order / Pay 运行包。**必须显式指定 7 个服务模块**，并统一使用 [Verify-ReleaseArtifacts.py](../scripts/ai/Verify-ReleaseArtifacts.py) 一次性完成构建、10 个制品完整性检查、零故障注入类审查、内嵌框架库字节码一致性核验及版本特征检查。

在独立构建目录使用 `git worktree` 构建，避免各版本 `target/*.jar` 互相覆盖：

```powershell
# 1. 创建隔离 worktree（基准 A / B-only / 候选 B 互不污染）
git worktree add ../wt-benchmark-a ea16206
git worktree add ../wt-control-b-only fdd42f7
git worktree add ../wt-candidate-b <FROZEN_CANDIDATE_B_SHA>

# 2. 使用统一核验工具构建并审计全部 10 个制品（7 AI + 3 Server，零故障注入类，内嵌库零陈旧）
#    首次联网拉依赖去掉 --offline；等价原生命令：
#    mvn -Pai -T 3 -pl ':lingcanvas-gateway-service,:lingcanvas-base-data-service,:lingcanvas-user-service,:lingcanvas-ai-campaign-service,:lingcanvas-ai-order-service,:lingcanvas-ai-pay-service,:lingcanvas-ai-creation-service' -am clean package -DskipTests
python -B scripts/ai/Verify-ReleaseArtifacts.py --worktree ../wt-benchmark-a  --variant benchmark-a    --build --clean --threads 3 --out benchmark-a-artifacts.json
python -B scripts/ai/Verify-ReleaseArtifacts.py --worktree ../wt-control-b-only --variant control-b-only --build --clean --threads 3 --out control-b-artifacts.json
python -B scripts/ai/Verify-ReleaseArtifacts.py --worktree ../wt-candidate-b  --variant candidate-b    --build --clean --threads 3 --out candidate-b-artifacts.json
```

> 每次切换版本后，须核对 `Verify-ReleaseArtifacts.py` 输出的 `ok=true`、`verified_jar_count=10`、`classes_sha256`、`embedded_libs_checked` 全匹配、`sha256` 及 `git rev-parse HEAD`，并随轮次证据归档。

---

## 3. 事务批量分档切换表（H02：固定拉取 32，只改单变量）

**固定变量**：`AI_CAMPAIGN_CONFIRM_PULL_SIZE=32`、`AI_CAMPAIGN_CONFIRM_RETRY_BATCH=4`、`AI_CAMPAIGN_CONFIRM_MAX_TX_ATTEMPTS=12`、`AI_CAMPAIGN_CONFIRM_MAX_SPLIT_DEPTH=5`、`AI_CAMPAIGN_CONFIRM_INVISIBLE_SECONDS=15`。

| 档位 | `AI_CAMPAIGN_CONFIRM_MAX_BATCH` | 目的 | 允许用于正式签收？ |
|---|---:|---|---|
| **Tier-32（默认）** | `32` | 健康路径最大合并提交，正式对照主档 | 是（需 ≥ 5 对正式 AB/BA） |
| **Tier-24** | `24` | 缩小首次回滚牵连上限快筛 | 快筛 2～3 轮；入选后须补齐 ≥ 5 对正式 AB/BA |
| **Tier-16** | `16` | 中等批量与首次回滚牵连平衡快筛 | 快筛 2～3 轮；入选后须补齐 ≥ 5 对正式 AB/BA |
| **Tier-8** | `8` | 方案第 1 节对照组（首次回滚最多牵连 7 正常单） | 快筛 2～3 轮；入选后须补齐 ≥ 5 对正式 AB/BA |
| **Tier-4（诊断）** | `4` | 仅用于诊断提交次数与刷盘开销拐点 | 仅诊断 |
| **Tier-1（单条回退）** | `1`（若需全单条对照须同步设 `AI_CAMPAIGN_CONFIRM_RETRY_BATCH=1`） | 回退至纯单条事务路径，用于极限故障隔离或应急降级 | 诊断 / 应急回退 |

### 切换、核验与恢复步骤

```powershell
# 1. 在独立测试栈 .env 文件（基于 deploy/ai/isolated.env.example）中只修改单变量（示例切换至 Tier-16）
#    AI_CAMPAIGN_CONFIRM_PULL_SIZE=32
#    AI_CAMPAIGN_CONFIRM_MAX_BATCH=16

# 2. 按第 3.1 节先渲染校验隔离性再重建隔离栈（自动完成 chown、5 账户授权、按版本 SQL 与预检）
python -B scripts/ai/Prepare-LoadTestStack.py reset `
  --project $testProject --variant candidate-b `
  --compose-file deploy/ai/compose.yaml --compose-file deploy/ai/compose.isolated.yaml `
  --env-file $testEnv --sql-dir "$worktreeDir/sql/ai"

# 3. 核验生效参数（启动日志必须打印目标 maxBatch，且零密钥泄露）
docker compose -f deploy/ai/compose.yaml -f deploy/ai/compose.isolated.yaml --env-file $testEnv --profile auth --profile ai --project-name $testProject logs campaign |
  Select-String -Pattern "Starting CampaignConfirmation SimpleConsumer|Effective runtime configuration"

# 4. 核验回退 / 恢复原配置（切回 AI_CAMPAIGN_CONFIRM_MAX_BATCH=32 / RETRY_BATCH=4 并重新核对启动日志）
```

> **安全回退要求**：回退事务批量上限前须等待在途确认事务提交完成并确认无悬挂未 ACK 消息；禁止在活动进行中切换扣库模式（`REDIS_MQ` ↔ `MYSQL`）或删除 `consumed_event` / `campaign_confirmation_exception` / `outbox_event`。

---

## 4. 双套部署配置切换（H06：本地配置 vs 发布示例配置）

完整参数差异见 [v92-e03-config-audit.md](v92-e03-config-audit.md)。每套配置在独立项目名与独立卷前缀下运行，**严禁复用默认卷名**：

| 配置组 | Compose 组合 | 关键资源与并发配置 | 独立卷前缀校验 |
|---|---|---|---|
| **Profile L（本地隔离压测配置）** | `-f deploy/ai/compose.yaml -f deploy/ai/compose.isolated.yaml --profile auth --profile ai` + 基于 `deploy/ai/isolated.env.example` 的隔离 `.env`（必填 `LC_VOLUME_PREFIX`、`LC_WORKTREE_DIR` 与 `2xxxx` 独立端口） | Campaign 池 `24`、单活动并发 `2`、Outbox `4` 槽 / 批 `32` / 扫描 `200ms`、Order 池 `16` / 线程 `16`，完整启用 `gateway/user/base-data` + 4 个 AI 服务 | `Prepare-LoadTestStack.py` 在 `down -v` 前渲染 JSON 确认所有已挂载卷均带独立前缀、零默认端口冲突 |
| **Profile P（发布示例隔离配置）** | `-f deploy/ai/compose.yaml -f deploy/ai/compose.production.yaml -f deploy/ai/compose.isolated-prod.yaml --profile auth --profile ai` + 基于 `production.env.example` 的隔离 `.env`（必填 `LC_RELEASE_VOLUME_PREFIX`、`LC_WORKTREE_DIR`、`LC_HTTP_PORT=28080`、`LC_HTTPS_PORT=28443`） | Campaign 池 `5`、单活动并发 `1`、Outbox `1` 槽 / 批 `8` / 扫描 `2000ms`、Order 池 `16` / 线程 `0 (SDK默认20)`，重置 `mailpit` 与内部端口、仅开放隔离 `web` 入口 | 确认全部挂载卷均带 `${LC_RELEASE_VOLUME_PREFIX}_*` 且零默认端口冲突 |

两套配置须分别执行 `docker compose ... config` 渲染脱敏快照并随轮次证据归档。

---

## 5. 观测开销对照协议（H01 / F13）

为回答「新增监控与采样是否引入可观性能损耗」，在 H01 中使用**同一候选构建（Candidate B）**按单变量对照，遵守以下边界：

1. **禁止关闭任何正确性保护**：消费去重、`consumed_event` 计数核验、运行时围栏、MySQL 严格落盘（`innodb_flush_log_at_trx_commit=1`）、RocketMQ `SYNC_FLUSH`、异常隔离落库及对账关联规则**在所有对照中均保持开启**。
2. **三层观测开关单变量对照**（每组在同一隔离栈复位流程下做配对比较）：
   - **基线观测态（默认发布配置）**：内置 Micrometer 计数/计时开启（零高基数业务 ID 标签），`AI_RECONCILIATION_ENABLED=false`，不挂载外置轮询采样脚本。
   - **叠加锁与 Outbox 采样态**：同上 + 并行运行 `python -B scripts/ai/Sample-DbLocksAndOutbox.py --compose-file deploy/ai/compose.yaml --compose-file deploy/ai/compose.isolated.yaml --env-file $testEnv --project $testProject --interval-ms 1000 --duration-seconds <轮次总秒数> --out "$evidenceDir/locks.json"`；比较吞吐、P99、MySQL CPU 与行锁等待差异，评估只读轮询脚本自身开销。
   - **叠加后台只读对账态**：同上 + `AI_RECONCILIATION_ENABLED=true`；评估对账定时扫描对四库 CPU、连接池占用及主链路 P99 的影响，未验证通过前生产默认保持 `false`。
3. **与原版 A 的内置观测开销对比**：在 H01 中将 Candidate B（默认观测态、`MAX_BATCH=32`）与 Benchmark A（`ea16206`）做 ≥ 5 对正式 AB/BA 配对，由 [Summarize-LoadPairs.py](../scripts/ai/Summarize-LoadPairs.py) 按中位数与 A/A Q3 自动判定是否存在退化。

---

## 6. 轮间复位与数据汇总标准命令链（供 H 阶段使用）

```powershell
# 1. 容量预算预检（超限时拒绝执行，明确区分默认 10,000 占位保护与扩容/轮换长稳）
python -B scripts/ai/Prepare-LoadTestStack.py budget `
  --qps 100 --duration 1800 --stock 180000 `
  --pay-ratio 0.6 --cancel-ratio 0.2 --natural-expiry-ratio 0.2 `
  --max-holds 10000

# 2. 轮间彻底复位（先渲染校验卷/端口/SQL 版本隔离再删卷 → broker chown → 5 服务 DB 账户授权 → 按 --variant 灌固定种子 → 建 15 Topic → 启动 auth+ai 全服务 → 自动执行 preflight）
python -B scripts/ai/Prepare-LoadTestStack.py reset `
  --project $testProject --variant <benchmark-a|control-b-only|candidate-b> `
  --compose-file deploy/ai/compose.yaml --compose-file deploy/ai/compose.isolated.yaml `
  --env-file $testEnv --sql-dir "$worktreeDir/sql/ai"

# 3. 压前污染检查（任何残留、未知 Broker/Redis 证据或版本表结构不符均以退出码 2 拒绝开跑）
python -B scripts/ai/Prepare-LoadTestStack.py preflight `
  --project $testProject --variant <benchmark-a|control-b-only|candidate-b> `
  --compose-file deploy/ai/compose.yaml --compose-file deploy/ai/compose.isolated.yaml `
  --env-file $testEnv --sql-dir "$worktreeDir/sql/ai" `
  --out "$evidenceDir/preflight.json"

# 4. 执行压测（短测保留原口径；长稳/混合支付使用 F11 --segmented + JSONL 流式落盘；支持重复传入 --compose-file）
# 短测（保留原口径）:
python -B scripts/ai/Test-CampaignLoad.py --compose-file deploy/ai/compose.yaml --compose-file deploy/ai/compose.isolated.yaml --env-file $testEnv --project $testProject `
  --gateway-port $gwPort --campaign-port $campPort --mode REDIS_MQ --arrival-rate 100 --duration 30 --workers 64 --lookup-qps 200

# 长稳混合（F11 分段生成 + 完成即入队实时查单 + 60/20/20 支付/取消/自然到期 + 末窗排空 + 15m 观察 + 同单 PAID->GRANT 分位数与自然到期收敛断言）:
python -B scripts/ai/Test-CampaignLoad.py --compose-file deploy/ai/compose.yaml --compose-file deploy/ai/compose.isolated.yaml --env-file $testEnv --project $testProject `
  --gateway-port $gwPort --campaign-port $campPort --mode REDIS_MQ --segmented `
  --arrival-rate 100 --duration 1800 --window-seconds 60 --workers 64 --seed 20261229 `
  --live-poll-qps 200 --live-poll-workers 16 --pay-ratio 0.6 --cancel-ratio 0.2 --natural-expiry-ratio 0.2 `
  --terminal-qps 100 --terminal-workers 8 --post-load-observe-seconds 900 --require-natural-expiry-converged `
  --max-holds-limit 200000 --allow-exceed-max-holds --output-jsonl "$evidenceDir/soak-100qps.jsonl"

# 5. 成对统计汇总（线性插值四分位、缺值不计零、空样本不报 P99、逐档对照 A/A Q3）
python -B scripts/ai/Summarize-LoadPairs.py --historical docs/ai-v91-loadtest-raw.json --aa aa-pairs.json --ab ab-pairs.json --out pair-report.json
```
