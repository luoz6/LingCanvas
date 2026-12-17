# 灵绘 V4.1 验收记录

2026-12-16 · 本地隔离环境 · 演示模型

## 接口样例

| 请求 | 观察结果 |
| --- | --- |
| `GET /api/templates?appId=102` | 返回商品场景模板。公开模型列表仅包含 `301` |
| `GET /api/templates/1001/models?templateVersion=1` | 游客收到 `401 UNAUTHORIZED`。登录后按账号资格返回可用模型及各模型的张数和描述长度限制 |
| `GET /api/templates/1001/models?templateVersion=999` | `409 TEMPLATE_CHANGED`，`details.templateVersion` 为当前版本 |
| `POST /api/batches/preview` | 普通账号预览 `302` 收到 `404 MODEL_UNAVAILABLE`。格式错误收到 `400 INVALID_ARGUMENT` |

使用普通账号和模型 `301` 预览。请求携带现有 `code` 和 `token` 请求头。

```json
{
  "templateId": "1001",
  "templateVersion": 1,
  "modelId": "301",
  "fields": {"subject": "白瓷杯"},
  "styles": ["warm", "daylight", "minimal"]
}
```

种子价格为每张 10 点，返回 `200`、`unitCredits=10`、`totalCredits=30`、`768 × 768`、按暖调木桌、自然侧光、纯色极简顺序渲染的三条提示词及 64 位十六进制 `previewHash`。错误响应的 `traceId` 与响应头 `X-Trace-Id` 一致。

## 回归与数据库断言

- Windows JDK 17 上串行执行 `mvn -Pai clean package`，165 项测试通过，6 项按既有环境条件跳过。测试 JVM 显式加载 Byte Buddy 代理并限制堆大小。前端 27 项测试和生产构建通过。
- MySQL 空库 Compose 初始化和已有库连续两次迁移均通过。空库验收包含中文标题及渲染内容。
- [Test-TemplatePreview.ps1](../scripts/ai/Test-TemplatePreview.ps1) 使用真实网关、签名登录和 Creation 验证公开列表、私有模型、预览、错误体和 TraceId。万相资格和剩余试用张数使用隔离测试数据。
- [TemplatePreviewTest](../lingcanvas-ai/lingcanvas-ai-creation-service/src/test/java/com/lingcanvas/ai/creation/TemplatePreviewTest.java) 核对规范化输入生成相同摘要，风格顺序、价格及来源任务改变时摘要随之变化，预览期间任务、算力流水、试用次数和 Outbox 均无新增。
- [batch.spec.ts](../lingcanvas-web/src/__tests__/batch.spec.ts) 覆盖游客登录后保留表单、按勾选顺序预览、切换账号中止请求并丢弃迟到报价。
- 浏览器在 1440 px 检查模板列表，在 390 px 检查工作台与横向溢出，并用键盘打开模板、填入示例和选择风格。报价通过真实网关脚本和前端自动化用例验证。

## 升级和回退

本阶段新增三个只读接口，试用资格沿用现有万相配置。已有库通过 [Start-V0.ps1](../scripts/ai/Start-V0.ps1) 执行 [19-creation-batches.sql](../sql/ai/19-creation-batches.sql)。新库通过 Compose 初始化同一脚本。

回退时一起恢复上一版本的网关、Creation 和前端构建，保留模板表和任务失败字段。若仅暂停模板访问，移除三个新增模板和预览路由，并使用上一版前端构建。
