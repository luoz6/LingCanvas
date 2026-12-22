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

### 校招只读预览

在 `lingcanvas-web` 安装依赖后运行 `npm run showcase`，打开[算力中心](http://127.0.0.1:4174/credits)或[广场](http://127.0.0.1:4174/)。独立 Vite 配置读取本地套餐和模板种子，模拟正在销售、即将开始和已售罄的场次。活动时间以预览服务启动时刻为基准。确认弹窗只展示金额，不创建订单。该模式不连接业务网关，不提供登录、支付或出图。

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

### 目录多级缓存

在 `deploy/ai/.env` 中设置 `AI_CATALOG_CACHE_ENABLED=true` 并运行 `./scripts/ai/Start-V0.ps1`，启动 Caffeine、普通 Redis 和 Canal 目录同步。默认关闭，关闭时直接查询 MySQL。开启后可执行 `./scripts/ai/Test-CatalogCdc.ps1` 来验证应用、套餐和模板变更能否触发失效。详见[缓存一致性与故障排查](docs/catalog-cache.md)。

### 多风格创作

在 `deploy/ai/.env` 中启用 `AI_BATCH_ENABLED=true`，运行本地启动脚本后，在 `lingcanvas-web` 目录执行 `npm run dev`。打开[多风格创作](http://127.0.0.1:5173/templates)，可按分类、模板名、示例描述或风格名筛选 8 个主题、64 种风格。[只读演示](http://127.0.0.1:4174/templates)也支持选图和估算。配图与生成提示词见[风格参考说明](docs/style-references.md)。

1. 搜索「青花瓷」，进入国风艺术，点击「随机灵感」和「推荐组合」。同一主题的样图使用相同主体，便于对比。演示模型每批最多 6 张，万相试用最多 2 张。预览报价免费，「避免出现」会写入画面提示词。
2. 「收藏风格」只记住风格和顺序。「保存为模板」会同时保存画面参数，按访客或登录账号、主题和版本区分。数据只保存在当前浏览器，共用设备时请及时移除含私人描述的模板。
3. 生成成功后，在批次详情选择 1:1、4:3、3:4、16:9 或 9:16 预览并导出单张 PNG。浏览器居中裁切，生成尺寸和 ZIP 原图保持不变。

本地启动脚本会应用 [27-style-templates.sql](sql/ai/27-style-templates.sql)。已有部署升级时，在第 26 号迁移后执行该文件，旧版模板仍供历史批次查询。运行 `./scripts/ai/Test-TemplatePreview.ps1` 可验证全部主题的推荐组合和报价，不提交出图。

### 演示建议

本地启动脚本会运行 [local-offers.sql](sql/ai/local-offers.sql)，为未改价的默认套餐按 UTC 日期初始化当天及次日两场限时活动，每场 50 份，每人限购一份。100 点和 350 点套餐交替，活动价分别为 ¥5.90 和 ¥19.90。相同日期重复启动不补库存、不延长时间。连续运行两天后不会自动续场。仅供本地演示。

1. 从广场进入算力中心，比较常规价与活动价。登录后核对金额，走模拟支付流程，从到账页查看关联流水。
2. 进入多风格创作，填入商品示例，选择三种风格。预览单价与合计，确认生成后查看冻结与逐张结算。本地模型只生成几何图案，图库照片和模板配图仅供构图参考。
3. 在任务中心打开已有批次，对比成功作品。失败项可按原参数重新报价，需逐张确认。流水筛选范围为最近 50 条，查找旧订单可按需加载更早记录。

单图草稿按工具区分，最近六条已受理的描述和未确认的请求保存在当前标签页的 `sessionStorage`，退出登录时清除。刷新后的未确认请求需要手动核对，不自动重发。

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
