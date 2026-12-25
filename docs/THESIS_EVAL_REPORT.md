# SmartDoc 企业知识库定量对比实验与端到端验收报告

- **评测时间**：2026-12-24 20:30:51
- **目标环境**：http://127.0.0.1:8088（Docker Lite 混合部署 + 本地 Ollama `qwen2.5:3b`）
- **综合验收结果**：**11 / 11 项通过**

## 实验一：RAG 分段与检索增强策略定量消融对比

| 检索/分段策略 | 测试题数 | Top-3 召回率 | 平均响应耗时 (ms) | 父段上下文还原命中 | Token 消耗特性 |
|---|---:|---:|---:|---:|---|
| FIXED_LENGTH | 5 | 100% | 211.8 | 0 | RAG上下文 |
| PARENT_CHILD | 5 | 100% | 252.8 | 10 | RAG上下文 |
| FAQ_DIRECT_HIT (0 Token) | 1 | 100.0% | 118 | 0 | 0 (零幻觉直出) |

## 实验二：混合部署路由与涉密数据零出域安全实测

| 测试场景 | 生效密级 | 实际路由通道 | 执行模型 | 联网拦截 | 云端外泄率 | 耗时 (ms) |
|---|---|---|---|---|---|---:|
| 涉密库 + 强制尝试开启联网 | SENSITIVE | local | qwen2.5:3b | True | 0% (已拦截) | 1342 |
| 跨库联合检索 (INTERNAL + SENSITIVE) | SENSITIVE | local | qwen2.5:3b | False | 0% (最高密级收敛) | 1763 |

## 实验三：1-14 项核心能力与安全防线端到端验收矩阵

| 编号 | 验收项目 | 结果 | 实测证据 |
|---|---|---|---|
| Item 6 | 在线新建纯文本 + 网页抓取 SSRF 防护 | ✅ PASS | docId=d5c611757a9152996f82abb3f1232415; 127.0.0.1拦截=True |
| Item 7 | SHA-256 内容指纹预检与重复入库拦截 | ✅ PASS | matchType=hash, hash=f348fefe6613... |
| Item 8 | 受控文档版本 LCS Diff 与一键回滚 | ✅ PASS | v1->v2(+3/-1), 回滚生成 v3 |
| Item 5 | 知识库检索命中测试台（Hit Testing） | ✅ PASS | FIXED_LENGTH=100%, PARENT_CHILD=100% (父段还原 10 次, Avg=252.8ms) |
| Item 4 | FAQ 专库零幻觉直出 + 负例防误触 | ✅ PASS | provider=faq-direct, tokens=0, latency=118ms, 负例误触=False |
| Item 12 | 轻量级知识图谱（MySQL两表）构建与多跳检索 | ✅ PASS | 实体=11, 关系=6, 命中三元组=2 |
| Item 13 | 场景助手预设 + 涉密库强锁禁联网 | ✅ PASS | 内置预设=3, provider=local, webBlocked=True |
| Item 1 & 2 | 多轮对话指代消解 + 引用原文抽屉字段 | ✅ PASS | rewritten=谁审批涉密项目的保密协议？, sources=1 |
| Item 3 | 全库联合最高密级收敛 + @文档严格限定 | ✅ PASS | sensitivity=SENSITIVE, provider=local, sources=1, onlyMentionedDoc=True |
| Item 9 & 10 | 企微连通性一键自检 + 推送告警明细 | ✅ PASS | overall=degraded, checks=5, alertLogs=2 |
| Item 11 | 弱口令提醒 + 管理员账号与在线会话管控 | ✅ PASS | weakPassword=True, users=8, adminActiveSessions=16 |
