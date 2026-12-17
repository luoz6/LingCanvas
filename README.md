# LingCanvas · 灵绘

LingCanvas 是一个 AI 图片创作与算力交易平台。用户可以在网页购买算力包、提交出图任务并下载私有作品。访客可以浏览灵感图库，选用图片描述开始创作。

## 前端预览

使用 Node.js 22.18 或以上版本，在仓库根目录运行以下命令。

```powershell
Set-Location lingcanvas-web
npm ci
npm test
npm run build
npm run preview
```

打开[应用广场](http://127.0.0.1:4173/)或[灵感社区](http://127.0.0.1:4173/explore)。[灵感图库](http://127.0.0.1:4173/explore?tab=inspiration)使用本地参考素材，可独立于网关浏览。选择描述只会填入草稿，实时作品、报价和生成需要启动业务服务。素材出处见[图库说明](docs/inspiration.md)。

图库右上角的书签可将参考图收藏到当前浏览器，登录后收藏的社区作品通过账号同步。在[我的收藏](http://127.0.0.1:4173/favorites)可以分别查看两类内容。

## 本地启动

准备 JDK 17、Maven 3.8+、PowerShell 7.2+ 和运行 Linux 容器的 Docker Desktop，在仓库根目录执行以下命令。

```powershell
./scripts/ai/Start-V0.ps1 -Verify
```

脚本会构建服务、启动本地依赖、初始化演示数据，并验证签名登录、模拟支付、算力发放、创作和私有下载。首次运行生成的 `deploy/ai/.env` 包含本机密钥，应与数据卷一同保管，勿提交到仓库。测试会保留模拟交易记录。

- [网关健康检查](http://127.0.0.1:16085/actuator/health)
- 在 `deploy/ai/.env` 中设置 `AI_COMMUNITY_ENABLED=true` 即可在本地启用社区，热门榜随社区一起启用。设置 `AI_COMMUNITY_RANK_ENABLED=false` 可关闭榜单。生产部署需要显式开启两个开关。热门榜只收录已公开并通过审核的社区作品。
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
