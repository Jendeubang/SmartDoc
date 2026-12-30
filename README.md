# SmartDoc 企业文档智能问答与知识中台

> 面向企业制度查询、SOP 问答与团队知识沉淀的 RAG（检索增强生成）微服务平台。

[![Java](https://img.shields.io/badge/Java-17-orange)](https://www.oracle.com/java/)
[![Spring Boot](https://img.shields.io/badge/Spring%20Boot-3.2-green)](https://spring.io/projects/spring-boot)
[![Vue](https://img.shields.io/badge/Vue-3-brightgreen)](https://vuejs.org/)
[![Docker](https://img.shields.io/badge/Docker-Compose-blue)](https://www.docker.com/)
[![CI](https://img.shields.io/badge/CI%2FCD-GitHub%20Actions-2088FF)](https://github.com/Jendeubang/SmartDoc/actions)
[![License](https://img.shields.io/badge/license-MIT-lightgrey)](LICENSE)

## 项目简介

SmartDoc 是一个基于 **Java 17、Spring Boot 3.2、Spring Cloud、Vue 3** 构建的企业文档问答与知识治理平台，围绕企业微信组织架构权限、受控文档管理、混合检索增强生成（RAG）、FAQ 零幻觉直出、群聊知识自动沉淀与问答盲区闭环等核心场景设计实现。

项目采用前后端分离微服务架构（6 个后端模块 + 26 个前端视图 + MySQL/Redis Stack/MinIO/RabbitMQ），支持本地 Docker Compose 一键启动，并已打通 GitHub Actions CI/CD（测试、构建、安全校验及 GHCR 镜像推送）。

## 核心能力

### 1. 企业微信组织架构与细粒度权限
- 同步企业微信通讯录部门树与成员映射（`sys_department` / `user`）
- 知识库支持按部门 / 成员授权（`kb_permission`），支持多级文件夹与独立权限
- 每个知识库与文件夹可明确指定 Owner（管理 / 审核 / 更新 / 删除职责）
- 网关层统一校验 JWT、`Refresh Token`（`HttpOnly; SameSite=Lax` Cookie）、页面 ACL（`PageAclGlobalFilter`）与公共认证接口 IP 限流
- **检索前权限过滤**：无权访问的知识库与文档在召回、重排与上下文构建前严格隔离，零越权泄露

### 2. RAG 混合检索与安全问答
- **父子分段（`PARENT_CHILD`）**：针对制度、SOP 优化切分边界，保留编号条款与章节完整性
- **双路召回 + 5 信号重排**：DashScope `text-embedding-v4` / Redis Stack HNSW 向量检索 + BM25 词法召回 + RRF 融合 + 内置零成本多信号重排（`BuiltinSignalReranker`）
- **企业术语词典（`kb_glossary_term`）**：支持 `MRB`、`IQC`、`IPQC`、`AQL`、`ECN`、`CAPA`、`LOTO` 等专业缩写与同义词双向扩展
- **多轮对话与溯源**：指代消解、SSE 流式回答、行内 `[1][2]` 引用溯源与原文抽屉对照、Markdown 富文本安全渲染
- **最高密级混合路由**：跨库联合检索自动按最高密级收敛，涉密库强制锁定本地 Ollama 推理并禁用联网
- **零 Token 快路**：日常问候直出 + **FAQ 专库（`kb_faq_entry`）** 高置信匹配（支持相似问与负例防误触，实测 50ms 级 0-Token 秒回）

### 3. 企微智能机器人与群聊自动沉淀
- 采用企业微信**智能机器人长连接（WebSocket）**，免公网回调接收群内提问与转发文件
- 清洗水聊后自动生成日 / 周 / 月归档，并**按群聊名称自动新建专属知识库**
- 机器人 `@提问` 的有效解答自动沉淀归档，避免知识流失

### 4. 受控文档治理与问答盲区闭环
- 上传支持 SHA-256 指纹去重、扩展名/文件头校验与 ClamAV 病毒扫描
- 受控文档 `doc_no` 编号、版本号、LCS Diff 对比、一键回滚与三级临期告警（逾期 / ≤7 天 / ≤30 天）
- **问答盲区闭环（`/feedback`）**：精准识别纯未命中拒答（不误伤带引用的部分边界回答），自动登记台账，支持**一键沉淀为标准 Markdown FAQ 并即时索引**

### 5. 评测中心、监控与文档工具箱
- 内置评测中心（`/ops`）：管理金标准评测题库，支持 Lexical（纯 BM25）与 Hybrid（混合检索）定量回归评测与定时巡检
- 全链路 Trace（`ai_rag_trace`）、ROI 与部门 Token 预算、依赖健康巡检面板
- 生产力工具箱：OCR、PDF 拆分/合并、Word/PDF 转换、表格导出 Excel、图像处理、ASR 会议纪要与智能练题

## 系统架构

```mermaid
flowchart LR
    UI["Vue 3 / Vite (:8088)"] --> GW["Gateway :8080"]
    GW --> USER["User Service :8081"]
    GW --> FILE["File Service :8082"]
    GW --> AI["AI Service :8083"]
    GW --> DOC["Document Service :8084"]
    USER --> MYSQL[("MySQL 8.0")]
    DOC --> MYSQL
    AI --> MYSQL
    FILE --> MINIO[("MinIO")]
    DOC --> MINIO
    USER --> REDIS[("Redis Stack 7.2")]
    AI --> REDIS
    FILE --> MQ[("RabbitMQ 3.8")]
    DOC --> MQ
    AI --> MQ
    AI --> WECOM["企业微信长连接机器人"]
    AI --> MODEL["Cloud LLM / Ollama"]
```

完整架构、RAG 检索链路与 12 张核心表 E-R 图见 [架构说明](docs/ARCHITECTURE.md)，接口清单见 [API 概览](docs/API.md)。

## 技术栈

| 模块 | 技术 |
| --- | --- |
| 前端 | Vue 3.5.25、Vite 4.5.3、Element Plus 2.14.0、Axios 1.13.5 |
| 后端 | Java 17、Spring Boot 3.2.0、Spring Cloud 2023.0.3、Spring AI 1.0.0-M4 |
| 数据与中间件 | MySQL 8.0、Redis Stack Server 7.2（RediSearch/HNSW）、MinIO、RabbitMQ 3.8、ClamAV 1.4 |
| AI 与检索 | DeepSeek / DashScope（`text-embedding-v4`）、Ollama 本地模型、HNSW + BM25 + RRF + 5 信号重排、Tesseract OCR |
| 工程与运维 | Docker Compose、Nginx 1.27、Actuator / Prometheus、GitHub Actions CI/CD（GHCR） |

## 快速启动

### 新主机一键环境体检与依赖安装（推荐）

在全新主机或演示环境部署前，可先运行环境体检脚本：自动检查硬件基线、WSL 2、Git、Docker / Compose、Ollama 本地模型、锁定的中间件镜像及 `.env` 强密钥与端口冲突，并支持对缺失或版本不合要求的组件**一键安装/升级**：

**Windows PowerShell：**

```powershell
# 1. 交互式：先输出体检表，发现缺失/旧版本后询问是否一键修复
.\deploy\setup-laptop.ps1

# 2. 全自动：一键安装/升级缺失组件 + 自动生成 .env + 启动 SmartDoc
.\deploy\setup-laptop.ps1 -AutoFix -StartAfterFix

# 3. 只读体检：仅检查不修改（适合上线前巡检与故障排查）
.\deploy\setup-laptop.ps1 -CheckOnly

# 4. 可选：同时检查/安装源码开发工具链（JDK 17、Node.js LTS、Maven）
.\deploy\setup-laptop.ps1 -IncludeDevTools -CheckOnly
```

> 也可以直接双击资源管理器中的 `deploy\setup-laptop.bat` 运行交互式体检与修复。

**macOS / Linux：**

```bash
chmod +x deploy/setup-laptop.sh
./deploy/setup-laptop.sh --auto-fix --start
```

### Docker Compose 一键部署（环境就绪后）

只需安装 Docker Desktop（建议至少 4 核 8 GB 内存）：

```powershell
git clone https://github.com/Jendeubang/SmartDoc.git
Set-Location SmartDoc
.\deploy\quickstart.ps1
```

Linux / macOS：

```bash
git clone https://github.com/Jendeubang/SmartDoc.git
cd SmartDoc
chmod +x deploy/quickstart.sh
./deploy/quickstart.sh
```

启动完成后访问：`http://localhost:8088`（管理员账号默认为 `admin`）。

## 项目结构

```text
SmartDoc/
├─ common/              公共返回、JWT、内部令牌与安全配置
├─ gateway-service/     API 网关、JWT 鉴权、Page ACL 与限流
├─ user-service/        用户、邀请制注册、部门、会话与企微通讯录
├─ file-service/        文件上传、SHA-256 指纹去重、MinIO 元数据
├─ document-service/    知识库、多级文件夹、ACL、版本 Diff 与治理
├─ ai-service/          RAG 混合检索、重排、FAQ、术语词典、评测、盲区与企微 Bot
├─ vue-test-app/        Vue 3 前端（26 个业务视图）
├─ init-db/             MySQL 初始化与增量迁移脚本
├─ deploy/              一键部署脚本与 Docker/Nginx 配置
├─ docs/                架构说明、API 概览、检索评测报告与安全测试文档
├─ evaluation/          评测题库、消融脚本与 JMeter 压测配置
└─ .github/workflows/   CI/CD 工作流（ci.yml / cd.yml）
```

## 测试、评测与技术文档

- **后端全量测试**：`./mvnw.cmd test`（覆盖 6 个模块、86 个测试类、262 项单元测试）
- **前端测试与构建**：`Set-Location vue-test-app; npm test; npm run build`（含 14 项单元测试）
- **RAG 检索与安全隔离评测报告**：[docs/THESIS_EVAL_REPORT.md](docs/THESIS_EVAL_REPORT.md)（含 26 题企业基准评测集 [thesis_bb_eval_26.json](evaluation/datasets/thesis_bb_eval_26.json) 与指标明细 [thesis_eval_metrics.csv](docs/thesis_eval_metrics.csv)）
- **系统架构与核心数据模型**：[docs/ARCHITECTURE.md](docs/ARCHITECTURE.md)
- **API 接口概览**：[docs/API.md](docs/API.md)
- **安全回归测试说明**：[docs/SECURITY_REGRESSION_TESTING.md](docs/SECURITY_REGRESSION_TESTING.md)

## 交付标准与生产部署建议

SmartDoc 已完成企业知识库问答与治理核心闭环（组织权限隔离、受控文档全生命周期管理、RAG 混合检索与多信号重排、FAQ 零 Token 直出、知识盲区闭环、企业微信长连接自动沉淀、评测中心与运维可观测性），并通过全栈容器化联调、后端 6 模块 262 项单元测试、前端单测及 GitHub Actions CI/CD 流水线验证。

面向企业内网或公网生产环境部署时，建议使用 `docker-compose.prod.yml` 并配套配置独立域名、HTTPS/TLS 证书、外部密钥托管（Vault / KMS）、定期备份恢复演练及容器资源配额策略。

## 许可证

本项目采用 MIT License，详见 [LICENSE](LICENSE)。
