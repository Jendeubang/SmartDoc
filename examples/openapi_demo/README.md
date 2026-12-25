# SmartDoc Open API 外部系统对接示例

面向企业现有 **ERP / OA / CRM / BI / 自研 Agent** 的标准化接入示例，仅依赖 Python 3 标准库。

## 核心接口

| 端点 | 方法 | 能力位要求 | 说明 |
| --- | --- | --- | --- |
| `/api/open/v1/spec` | `GET` | 公开 | 获取 OpenAPI 3.0.3 规范 JSON |
| `/api/open/v1/retrieve` | `POST` | `retrieve` | 权限感知片段检索（支持 `X-Acting-User-ID`） |
| `/api/open/v1/chat` | `POST` | `chat` | 混合路由带引用问答（支持 `X-Acting-User-ID`） |
| `/api/open/v1/documents/upsert` | `POST` | `ingest` | 按 `externalId` 幂等写入/更新文档并触发索引 |

## 快速运行

```bash
python examples/openapi_demo/smartdoc_openapi_demo.py \
  --base-url http://127.0.0.1:8080 \
  --api-key "sk-sd-替换为后台签发的Key" \
  --acting-user "zhangsan"
```
