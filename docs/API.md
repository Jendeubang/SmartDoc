# SmartDoc API 概览

所有业务请求建议通过前端代理（`http://localhost:8088`）或网关（`http://localhost:8080`）访问。除登录、注册和健康检查外，请在请求头携带：

```http
Authorization: Bearer <JWT>
```

> 精确请求/响应字段以各微服务 Swagger/OpenAPI 文档及源码控制器为准。

## 一、用户与组织（`user-service`）

- `POST /api/users/login`：账号登录，返回 JWT 并下发 `HttpOnly` Refresh Token Cookie
- `POST /api/users/register`：新用户注册（默认开启邀请码受控注册）
- `POST /api/users/refresh`：刷新访问令牌
- `GET /api/users/me` / `PUT /api/users/me`：查询与更新当前用户资料
- `GET /api/admin/users`：管理员成员列表与在线会话管控
- `POST /api/wecom/sync`：同步企业微信通讯录部门与成员

## 二、文件管理（`file-service`）

- `POST /api/files/upload`：单文件上传（含 SHA-256 指纹、扩展名、文件签名校验与病毒扫描）
- `POST /api/files/upload-multiple`：多文件批量上传
- `GET /api/files/download/{fileId}`：下载文件
- `GET /api/files/preview/{fileId}`：预览文件
- `DELETE /api/files/{fileId}`：删除文件

## 三、文档、知识库与权限（`document-service`）

- `GET /api/knowledge-bases`：查询当前用户有权访问的知识库列表
- `POST /api/knowledge-bases`：创建知识库（支持设置密级与 Owner）
- `GET /api/knowledge-bases/{kbId}/documents`：查询指定知识库下文档（自动执行 ACL 校验）
- `POST /api/knowledge-bases/{kbId}/folders`：创建多级知识库文件夹
- `GET /api/knowledge-bases/{kbId}/permissions` / `POST /api/knowledge-bases/{kbId}/permissions`：管理部门/成员 ACL
- `GET /api/documents/{id}` / `PUT /api/documents/{id}` / `DELETE /api/documents/{id}`：文档读取、更新与移入回收站
- `GET /api/documents/trash` / `POST /api/documents/{id}/restore` / `DELETE /api/documents/{id}/purge`：回收站管理
- `GET /api/documents/toolbox/jobs` / `POST /api/documents/toolbox/jobs/{jobId}/retry` / `GET /api/documents/toolbox/jobs/{jobId}/result`：工具箱异步任务中心

## 四、受控文档治理与页面 ACL（`document-service`）

- `GET /api/governance/documents`：受控文档治理台账（编号、版本、复审日期）
- `GET /api/governance/documents/{id}/diff` / `POST /api/governance/documents/{id}/rollback`：版本 LCS Diff 对比与回滚
- `GET /api/governance/page-acl/policy` / `PUT /api/governance/page-acl/policy`：页面级访问策略配置（即时刷新网关 Redis 缓存）

## 五、RAG 检索与智能问答（`ai-service`）

- `POST /api/ai/rag/index` / `POST /api/ai/rag/index/segment`：文档向量索引（支持 `AUTO` / `FIXED_LENGTH` / `CHAPTER` / `PARENT_CHILD`）
- `GET /api/ai/rag/search`：向量相似度检索（涉密库自动锁定本地检索）
- `GET /api/ai/rag/search/hybrid`：向量 + BM25 混合检索
- `GET /api/ai/rag/search/hybrid/rerank`：混合检索 + 5 信号重排序（`strategy=HYBRID`）
- `POST /api/ai/kb-chat/ask`：知识库问答（支持单库或 `__ALL__` 跨库联合检索、FAQ 0-Token 直出、引用溯源与自动盲区登记）
- `POST /api/ai/kb-chat/ask/stream`：知识库 SSE 流式问答
- `POST /api/ai/agent/execute` / `GET /api/ai/agent/tools`：Agent 任务执行与工具清单
- `POST /api/ai/meeting-minutes/audio`：录音 ASR 转会议纪要

## 六、术语词典、FAQ 专库与盲区闭环（`ai-service`）

- `GET /api/ai/glossary` / `POST /api/ai/glossary` / `DELETE /api/ai/glossary/{id}`：企业同义词与缩写词典管理（含双向检索扩展）
- `GET /api/ai/faq` / `POST /api/ai/faq` / `PUT /api/ai/faq/{id}` / `DELETE /api/ai/faq/{id}` / `POST /api/ai/faq/import`：FAQ 专库（标准问、相似问、负例防误触、批量导入）
- `GET /api/ai/feedback` / `GET /api/ai/feedback/summary` / `PUT /api/ai/feedback/{id}`：问答反馈与知识盲区台账
- `POST /api/ai/feedback/{id}/promote-faq`：一键将盲区沉淀为标准 Markdown FAQ 并即时索引

## 七、评测中心、监控与运维（`ai-service`）

- `GET /api/ai/monitor/summary` / `GET /api/ai/monitor/traces` / `GET /api/ai/monitor/traces/{traceId}`：RAG 调用汇总与单次 Trace 详情
- `GET /api/ai/monitor/roi` / `PUT /api/ai/monitor/dept-budgets/{deptId}`：ROI 与部门 Token 预算
- `GET /api/ai/monitor/eval/suites` / `POST /api/ai/monitor/eval/suites` / `POST /api/ai/monitor/eval/suites/{id}/run` / `GET /api/ai/monitor/eval/runs`：评测题库管理与 Lexical/Hybrid 回归评测
- `GET /api/ai/monitor/eval/schedules` / `PUT /api/ai/monitor/eval/schedules/{suiteId}`：定时评测回归任务
- `GET /api/ai/monitor/ops-health`：系统与依赖组件健康度巡检

## 八、企业微信机器人与群聊自动沉淀（`ai-service`）

- `GET /api/ai/chat-capture/archives` / `POST /api/ai/chat-capture/archives/refresh`：群聊自动生成的日/周/月归档
- `GET /api/ai/chat-capture/candidates` / `POST /api/ai/chat-capture/candidates/{id}/approve`：候选知识采集与入库
- `GET /api/ai/chat-capture/attachments` / `POST /api/ai/chat-capture/attachments/upload`：群聊图片与文件自动分拣沉淀
- `GET /api/ai/chat-capture/policies` / `POST /api/ai/chat-capture/policies` / `DELETE /api/ai/chat-capture/policies/{chatId}`：按群自动建库与沉淀策略配置

## 九、健康检查与指标

- `GET /actuator/health`：健康状态
- `GET /actuator/info`：应用信息
- `GET /actuator/prometheus`：Prometheus 监控指标
