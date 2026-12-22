# V7.2 单机发布

生产 Compose 使用七个业务 JRE 镜像、独立签名服务与 Nginx。Nginx 提供 HTTPS、灵感图库与 API 入口。其余容器通过内部 Docker 网络通信。

## 构建

在具备 Java 17、Maven、Node.js 22.18 及 Docker Compose 的构建机上，从源码根目录运行。

```powershell
./scripts/ai/Build-Release.ps1 -Release v7.2 -OutputDirectory ../lingcanvas-v7.2 -SaveImages
```

发布目录包含版本化 JAR、前端 dist、镜像归档、部署配置和 `release.json`。清单记录 Git 基线、工作树状态、文件 SHA-256、镜像 ID 和字节数。传送到目标机后校验清单，再加载镜像。

```powershell
$release = Get-Content -Raw ./release.json | ConvertFrom-Json
foreach ($file in $release.files) {
    if ((Get-FileHash -LiteralPath $file.path).Hash -ine $file.sha256) { throw "Digest mismatch for $($file.path)" }
}
docker image load --input images.tar
```

## 初始化和启动

可选的目录同步默认关闭。启用前预拉取 `canal/canal-server:v1.1.8`，将 `AI_CATALOG_CACHE_ENABLED` 设为 `true` 并为 `AI_CANAL_PASSWORD` 单独生成 32 位十六进制随机值。初始化脚本将创建复制账号，启动 cdc 配置下的 Canal，并验证 binlog 连接。该账号具有实例级复制权限，仅在可信网络内使用。升级时保留 Canal 游标卷，停止整套服务时也要带上 `--profile cdc`。

在发布目录之外准备环境文件、HTTPS 证书链和私钥、专用 RSA 渠道密钥。TLS 证书需要覆盖 `LC_PUBLIC_ORIGIN` 使用的域名。生产环境采用可受信任的证书，签名容器的 UID 1000 应能读取渠道私钥。公开访问时将 `LC_WEB_BIND` 配置为目标机入口地址。镜像和发布目录只携带环境变量样例。

签名渠道可用 `openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048` 生成私钥，再用 `openssl pkey -pubout` 导出公钥。给每个数据库账户和内部服务分别创建随机凭据。由初始化脚本写入专用渠道的公钥，私钥由认证进程只读挂载。

```powershell
$releaseEnv = '/etc/lingcanvas/production.env'
./scripts/ai/Initialize-Release.ps1 -EnvFile $releaseEnv -ChannelPublicKeyFile /etc/lingcanvas/auth/web-channel.pub.pem
docker compose --env-file $releaseEnv -f deploy/ai/compose.yaml -f deploy/ai/compose.production.yaml --profile auth --profile ai up -d --wait
```

首次使用空数据卷时，MySQL 自动应用发布 SQL。已有卷需在维护窗口暂停写入、备份和按顺序迁移，初始化脚本会检查版本。重复初始化保留渠道和账户的现有凭据。Compose 覆盖通过重置开发端口与 JAR 挂载实现独立交付。 [Compose 合并规则](https://docs.docker.com/reference/compose-file/merge/)

模拟支付保持开启，Creation 使用演示生成器，运营写入和对账默认关闭。SSE 经过 HTTPS 原样流式传输。默认 Creation 上限为 384 MiB 堆、5 个数据库连接，后续对照使用 `LC_CREATION_HEAP_MIB` 与 `LC_CREATION_POOL_SIZE`。
