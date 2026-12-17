# LingCanvas · 灵绘

LingCanvas 是一个 AI 图片创作与算力交易平台。用户可以在网页购买算力包、提交出图任务并下载私有作品。访客可以在技术演示中心回放算力结算、比较调度策略和查看隔离测试报告。

## 技术演示

使用 Node.js 22.18 或以上版本，在仓库根目录运行以下命令。预览的案例、对照和报告随前端构建发布。

```powershell
Set-Location lingcanvas-web
npm ci
npm test
npm run build
npm run preview
```

- [案例回放](http://127.0.0.1:4173/demo)
- [三图案例第 3 步](http://127.0.0.1:4173/demo/traces/batch-partial?step=3)
- [调度对照](http://127.0.0.1:4173/demo/scheduling)
- [采集、验证与实测边界](docs/ai-v7.1-validation.md)

## 本地启动

准备 JDK 17、Maven 3.8+、PowerShell 7.2+ 和运行 Linux 容器的 Docker Desktop，在仓库根目录执行以下命令。

```powershell
./scripts/ai/Start-V0.ps1 -Verify
```

脚本会构建服务、启动本地依赖、初始化演示数据，并验证签名登录、模拟支付、算力发放、创作和私有下载。首次运行生成的 `deploy/ai/.env` 包含本机密钥，应与数据卷一同保管，勿提交到仓库。测试会保留模拟交易记录。

- [网关健康检查](http://127.0.0.1:16085/actuator/health)
- 仅编译和执行无外部依赖的测试可运行 `mvn clean package`。
- 默认使用模拟支付和本地演示生成器。万相接口需要单独启用，会向上游发送提示词并可能产生费用。

## 目录

| 路径 | 内容 |
| --- | --- |
| [lingcanvas-ai](lingcanvas-ai) | 套餐、购买、订单、支付、算力、图片创作、RocketMQ 与 Outbox |
| [lingcanvas-server](lingcanvas-server) | 网关、用户、渠道数据服务 |
| [lingcanvas-server-client](lingcanvas-server-client) | 登录依赖的客户端和数据对象 |
| [sql/ai](sql/ai) | 数据库结构和演示数据 |
| [deploy/ai](deploy/ai) | MySQL、Redis、RocketMQ、MinIO 和应用容器 |
| [scripts/ai](scripts/ai) | 启动、验证与隔离测试脚本 |

业务消息由 RocketMQ 传递。Redis 用于会话、缓存与限流。每个业务服务在自己的数据库事务内保存业务数据和待投递消息。

## 文档

- [运行手册与接口示例](docs/ai-v0-runbook.md)
- [平台规划与阶段验收](docs/ai-creation-platform-plan.md)
- [V7.2 构建与部署](docs/ai-v7.2-release.md)
- [V7.2 隔离验收](docs/ai-v7.2-validation.md)
- [交易和创作设计](docs/ai-creation-v1-v2-design.md)
- [Apache License 2.0](LICENSE)
