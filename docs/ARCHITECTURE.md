# SmartDoc 系统架构说明

> 本文档面向毕业设计论文与工程交付审阅，完整描述 SmartDoc 企业文档问答系统的微服务边界、RAG 检索增强链路、权限隔离模型与核心数据库表结构。

## 一、整体微服务架构

```mermaid
flowchart LR
    UI["Vue 3 / Vite 前端 (:8088)"] --> GW["Gateway Service (:8080)<br/>JWT 鉴权 · Page ACL · 限流"]
    GW --> USER["User Service (:8081)<br/>账号 · 部门 · 会话 · 企微通讯录"]
    GW --> FILE["File Service (:8082)<br/>上传 · SHA-256 去重 · 分片 · 病毒扫描"]
    GW --> DOC["Document Service (:8084)<br/>知识库 · 文件夹 · 权限 · 版本 · 治理"]
    GW --> AI["AI Service (:8083)<br/>RAG · 5信号重排 · FAQ · 评测 · 企微Bot"]

    USER --> MYSQL[("MySQL 8.0<br/>(doc_ai)")]
    DOC --> MYSQL
    AI --> MYSQL
    FILE --> MINIO[("MinIO<br/>对象存储")]
    DOC --> MINIO
    USER --> REDIS[("Redis Stack 7.2<br/>向量 · 会话 · ACL缓存")]
    AI --> REDIS
    FILE --> MQ[("RabbitMQ 3.8<br/>异步任务解耦")]
    DOC --> MQ
    AI --> MQ
    AI --> WECOM["企业微信<br/>通讯录 · 长连接智能机器人"]
    AI --> LLM["混合模型路由<br/>Cloud LLM / 本地 Ollama"]
```

### 请求安全与身份链路
1. Vue 前端统一访问 Nginx 反向代理（`:8088`），转发至 `gateway-service:8080`。
2. 网关校验 JWT 与 `Refresh Token`（`HttpOnly; SameSite=Lax` Cookie），执行 `PageAclGlobalFilter`（Redis 缓存即时失效）和公共认证接口 IP 滑动窗口限流。
3. 网关剥离客户端伪造的身份头后，注入可信 `X-User-Id`、`X-User-Role`、`X-Organization-Id`，微服务之间通过内部服务令牌校验调用来源。
4. 各业务服务二次执行基于企业微信通讯录部门（`sys_department`）和知识库/文件夹 Owner + ACL（`kb_permission` / `kb_folder_permission`）的细粒度权限控制。

---

## 二、RAG 检索增强与安全问答完整链路

```mermaid
flowchart TD
    Q["用户自然语言提问"] --> ST{"零 Token 快路?"}
    ST -- "日常问候" --> DIRECT1["问候语直接回复 (0 Token)"]
    ST -- "FAQ 高置信命中且未触发负例" --> DIRECT2["FAQ 专库直出 (0 Token)"]
    ST -- "正常知识问答" --> RW["多轮指代消解 + 术语词典扩展<br/>(kb_glossary_term)"]

    RW --> PERM["检索前权限收敛<br/>(获取当前用户可见 KB/文档 ID 集合)"]
    PERM --> VEC["HNSW / Redis 向量召回"]
    PERM --> BM25["BM25 关键词召回"]
    VEC --> RRF["RRF 融合 + 5 信号零成本重排<br/>(标题/关键词/术语/新鲜度/命中位置)"]
    BM25 --> RRF
    RRF --> PC["PARENT_CHILD 父段上下文还原<br/>(保留编号条款与章节完整性)"]

    PC --> ROUTE{"最高密级混合路由<br/>(PUBLIC/INTERNAL vs SENSITIVE)"}
    ROUTE -- "涉密/受限" --> LOCAL["强制本地 Ollama 推理<br/>(禁联网 · 零出域)"]
    ROUTE -- "公开/内部" --> CLOUD["云端 LLM 推理 / 流式 SSE"]

    LOCAL --> OUT["行内引用 [1][2] 溯源 + 流式输出"]
    CLOUD --> OUT
    OUT --> TRACE["全链路写入 ai_rag_trace"]
    OUT --> BLIND{"纯未命中拒答?"}
    BLIND -- "是" --> FB["自动登记 qa_feedback 盲区台账<br/>(支持一键沉淀标准 FAQ)"]
    BLIND -- "否" --> DONE["结束"]
```

### 关键设计亮点
- **检索前权限过滤（Pre-Retrieval Filtering）**：无权访问的知识库/文档 ID 在向量检索、BM25 与重排阶段之前即被排除，避免越权片段进入上下文或产生信息泄露。
- **双通道召回 + 5 信号重排**：结合语义向量（`text-embedding-v4` / Redis Stack HNSW）与 BM25 词法匹配，再通过 RRF 融合和内置零成本多信号重排（`BuiltinSignalReranker`）抑制碎片化误命中。
- **父子分段（`PARENT_CHILD`）**：针对企业制度、SOP 文档优化分段边界，避免编号条款与短章节过度切碎，以子段精准匹配、以父段完整送入 LLM。
- **涉密最高密级收敛**：联合检索多个知识库时，自动按命中范围中最高密级决策路由；只要包含 `SENSITIVE` / `RESTRICTED` 库，即锁定本地模型并强制禁用联网搜索。
- **问答闭环**：基于 `KbChatService.isNoHitAnswer` 精准识别纯拒答（避免将带引用的部分边界回答误登记为盲区），自动沉淀至 `/feedback`，管理员可一键转为标准 FAQ 并即时索引。

---

## 三、文档处理与企微群聊沉淀链路

```mermaid
sequenceDiagram
    participant UI as Web / 企微机器人
    participant GW as Gateway
    participant FS as File Service
    participant DS as Document Service
    participant AI as AI Service
    participant M as MinIO

    UI->>GW: 上传文件 / 群聊消息转发
    GW->>FS: 校验大小/类型/SHA-256 指纹/ClamAV
    FS->>M: 写入存储桶并发布 MQ 事件
    FS->>DS: 创建文档元数据与受控版本 (V1.0)
    DS->>AI: 异步触发 PARENT_CHILD 切分与向量索引
    AI-->>DS: 更新索引状态与治理台账
```

- **企微长连接智能机器人（WebSocket）**：免公网回调接收群内 `@机器人` 提问与文件，支持清洗水聊后自动生成日/周/月归档，并按群名称自动新建对应知识库。
- **受控文档全生命周期治理**：支持 `doc_no`、版本号、`V1->V2` LCS Diff 对比、一键回滚与三级临期告警（已逾期 / ≤7天 / ≤30天）。

---

## 四、核心数据库表结构（12 张核心表，E-R 摘要）

```mermaid
erDiagram
    sys_department ||--o{ user : "所属部门"
    user ||--o{ knowledge_base : "Owner 管理"
    knowledge_base ||--o{ kb_folder : "包含目录"
    knowledge_base ||--o{ kb_permission : "部门/成员授权"
    knowledge_base ||--o{ document : "归属文档"
    document ||--o{ document_version : "历史版本"
    document ||--o| document_governance : "受控治理属性"
    user ||--o{ kb_chat_conversation : "发起对话"
    kb_chat_conversation ||--o{ kb_chat_message : "消息明细"
    user ||--o{ ai_rag_trace : "调用追踪"
    ai_rag_trace ||--o| qa_feedback : "反馈/自动盲区"
```

| 序号 | 表名 | 所属域 | 核心字段 | 说明 |
|---:|---|---|---|---|
| 1 | `user` | 用户权限 | `id`, `username`, `role`, `dept_id`, `wecom_user_id`, `status` | 平台账号与企微成员映射 |
| 2 | `sys_department` | 组织架构 | `id`, `name`, `parent_id` | 企微同步部门树，驱动知识库自动授权 |
| 3 | `knowledge_base` | 知识库 | `id`, `name`, `owner_user_id`, `visibility`, `sensitivity_level`, `deleted` | 知识库元信息、Owner 与密级策略 |
| 4 | `kb_folder` | 目录结构 | `id`, `knowledge_base_id`, `parent_id`, `name` | 支持多级子文件夹组织 |
| 5 | `kb_permission` | 细粒度授权 | `knowledge_base_id`, `subject_type`, `subject_id`, `role` | 按 `DEPT` / `USER` 授予读/写/管理权限 |
| 6 | `document` | 文档资产 | `id`, `title`, `knowledge_base_id`, `folder_id`, `content_hash`, `status` | 文档主记录与 SHA-256 指纹 |
| 7 | `document_version` | 版本管理 | `id`, `document_id`, `version`, `content`, `created_by` | 支持 Diff 对比与一键回滚 |
| 8 | `document_governance` | 受控治理 | `document_id`, `doc_no`, `version`, `effective_date`, `review_due_at` | 受控编号、密级复审与临期预警 |
| 9 | `kb_chat_conversation` | 问答会话 | `id`, `user_id`, `knowledge_base_id`, `title`, `updated_at` | 工作台多轮对话会话 |
| 10 | `kb_chat_message` | 问答消息 | `id`, `conversation_id`, `role`, `content`, `sources_json` | 保存消息与引用来源 JSON |
| 11 | `ai_rag_trace` | 可观测性 | `trace_id`, `user_id`, `route_provider`, `sensitivity_level`, `duration_ms`, `cost_cny` | RAG 全链路耗时、路由与 Token 成本追踪 |
| 12 | `qa_feedback` | 质量闭环 | `id`, `trace_id`, `knowledge_base_id`, `question`, `rating`, `correction`, `status` | 点赞/点踩/自动盲区登记与 FAQ 沉淀台账 |

> 其余辅助表（共 55+ 张）覆盖企业术语词典（`kb_glossary_term`）、FAQ 专库（`kb_faq_entry`）、轻量知识图谱（`kb_entity` / `kb_relation`）、评测中心（`ai_eval_suite` / `ai_eval_run`）、企微群聊沉淀（`chat_capture_policy` / `chat_capture_message` / `chat_capture_archive`）与审计/告警日志（`sys_audit_log` / `wecom_alert_log`）。

---

## 五、高可用与工程化保障

- **容器健康检查与依赖编排**：所有微服务接入 Spring Actuator `/actuator/health`，Compose 统一编排启动顺序。
- **数据边界**：MySQL 存业务与追踪台账，Redis Stack 存向量/会话/ACL 缓存，MinIO 存原始文件与解析正文，RabbitMQ 解耦异步解析与工具箱任务。
- **CI/CD 自动化**：通过 `.github/workflows/ci.yml`（后端测试、前端构建与单测、Compose 校验、安全扫描）和 `.github/workflows/cd.yml`（构建推送镜像至 GHCR）实现持续集成与交付。
