# 智库 · 企业级 AI 知识库问答系统

[![CI](https://github.com/ltx20200710/enterprise-ai-knowledge-base/actions/workflows/ci.yml/badge.svg)](https://github.com/ltx20200710/enterprise-ai-knowledge-base/actions/workflows/ci.yml)
![Java 17](https://img.shields.io/badge/Java-17-orange)
![Spring Boot 3.2](https://img.shields.io/badge/Spring%20Boot-3.2.5-brightgreen)
![LangChain4j](https://img.shields.io/badge/LangChain4j-1.25.0-018790)
![Vue 3.5](https://img.shields.io/badge/Vue-3.5-42b883)
![MCP](https://img.shields.io/badge/MCP-JSON--RPC%202.0-0b4f6c)
![License MIT](https://img.shields.io/badge/License-MIT-blue)

面向企业内部文档的智能问答系统：制度、流程、产品与技术文档统一入库，员工以自然语言提问，系统检索相关片段生成**带引用来源**的回答；按部门做权限隔离；知识库能力同时通过 **MCP（Model Context Protocol）** 协议封装为标准工具服务，供外部 AI 客户端 / Agent 以统一协议发现与调用。

![问答与引用](docs/demo/pages/02-chat-citations.png)

## 功能概览

- **知识问答**：SSE 流式输出、引用卡片可展开原文片段、正文 `[n]` 上标与引用卡片联动、多轮会话、知识库范围选择、无依据时明确拒答不编造
- **文档流水线**：PDF / Word(.docx) / Markdown / TXT 上传，异步解析 → 标题/段落感知切分 → 向量化，状态机（排队/解析/切分/向量化/完成/失败）与进度反馈，失败可重试，片段可预览
- **混合召回**：向量余弦 + BM25 关键词双路召回，RRF 融合后特征重排序（融合分 + 标题/章节命中 + 关键词覆盖）
- **权限隔离**：人力资源 / IT / 产品 / 财务四部门知识库 + 公司公开库；检索阶段即按部门过滤，财务薪酬文档对其他部门员工不可见、不可检索
- **MCP 工具服务**：JSON-RPC 2.0 over HTTP（Streamable HTTP），`initialize / tools/list / tools/call`，工具 `search_documents`、`get_department_directory`、`get_document_chunk`；API Key / JWT 鉴权、部门权限、参数校验、调用上限、全量审计
- **Agent 工具层**：LangChain4j `@Tool` 工具注册表，参数校验、单轮调用上限、超时兜底；写操作只引导二次确认，不直接执行
- **成本治理**：token 用量按用户 / 知识库统计与配额、相同问题缓存（带权限维度）、问答与 MCP 限流
- **效果评估**：47 条标注问答集（含同义/口语/错别字改写、近域拒答与越权场景），一键评估命中率、Top1、MRR、引用准确与拒答 Precision/Recall，结果留痕
- **管理端**：运营看板（问答量、命中率、token 分布、热门问题）、用户与角色管理、评估、审计日志

| 知识库与文档 | MCP 工具 |
|---|---|
| ![知识库](docs/demo/pages/03-knowledge.png) | ![MCP](docs/demo/pages/04-mcp.png) |
| 管理看板 | 效果评估 |
| ![看板](docs/demo/pages/05-admin-dashboard.png) | ![评估](docs/demo/pages/07-admin-eval.png) |

## 系统架构

![架构图](docs/architecture.svg)

## 技术栈

- 后端：Spring Boot 3.2.5、Java 17、LangChain4j 1.25.0、PDFBox、Apache POI、JWT、BCrypt
- 前端：Vue 3.5、TypeScript（strict，`any` 为 0）、Pinia、Element Plus（按需引入）、Axios、Vue Router、Vite
- 数据：PostgreSQL + pgvector（prod 向量近邻 SQL 召回）、Redis（prod 问答缓存）、H2（local 零依赖运行）
- 工程化：ESLint / Prettier / Vitest、GitHub Actions CI、Docker Compose

## 快速开始

零外部依赖本地运行（H2 + 进程内向量检索 + 本地抽取式生成）：

```bash
./start.sh            # 构建前端（如需）+ 打包后端，访问 http://localhost:8082
```

或手动：

```bash
cd frontend && npm install && npm run build   # 产物输出到后端 static 目录
cd .. && mvn -DskipTests package
java -jar target/enterprise-rag-1.0.0.jar
```

演示账号（种子数据）：`admin / admin123`（系统管理员）、`hr_admin`、`it_admin`、`fin_admin / admin123`（部门管理员）、`zhangsan`（产品部）、`lisi`（财务部）、`wangwu`（IT 部）`/ user123`（员工）。用 `wangwu` 与 `lisi` 分别问薪酬问题可对照权限隔离效果。

接入真实大模型（OpenAI 兼容接口）：

```bash
LLM_API_KEY=<你的key> LLM_BASE_URL=https://api.openai.com/v1 LLM_CHAT_MODEL=gpt-4o-mini \
  java -jar target/enterprise-rag-1.0.0.jar
```

配置后问答生成经 LangChain4j AiServices + 工具调用真实模型，检索与引用链路不变；未配置时走本地抽取式引擎，回答全部来自原文片段。

生产部署（PostgreSQL + pgvector + Redis）：

```bash
cp .env.example .env   # 填写 JWT_SECRET（必填，至少 32 字符）等
docker compose up -d --build
```

## MCP 接入

端点 `POST /mcp`，JSON-RPC 2.0，鉴权 Header `X-Api-Key: <在 MCP 工具页创建>` 或 `Authorization: Bearer <登录令牌>`：

```bash
curl -X POST http://localhost:8082/mcp \
  -H "Content-Type: application/json" \
  -H "X-Api-Key: <你的 API Key>" \
  -d '{"jsonrpc":"2.0","id":1,"method":"tools/call",
       "params":{"name":"search_documents","arguments":{"query":"出差住宿标准","topK":3}}}'
```

完整实测脚本：`python3 scripts/mcp_client.py`（握手 → 列工具 → 检索 → 越权拒绝 → 参数校验 → 审计，共 13 步）。

## 核心设计

- **切分**：标题/中文序号感知，目标约 400 字、重叠 60 字，保留章节信息供引用溯源
- **检索**：查询预处理（停用词过滤、同义词/口语/错别字降权扩展、中文数字归一化、繁简转换）后，384 维向量余弦与 BM25（中文 bigram 分词）双路召回，RRF（k=60）融合，特征重排序；标题/章节入索引文本；最高相关度低于阈值（0.18，47 条标注集标定：应答最低约 0.20、应拒答最高约 0.15）明确拒答
- **引用**：回答强制标注 `[n]` 并给出文档与章节；弱相关与同章节重复片段不进入引用
- **权限**：权限在检索阶段过滤而非提示词约束；MCP 工具与网页问答共用同一权限模型，越权调用拒绝并记审计
- **安全**：BCrypt 密码（注册与改密统一 8~72 位、改密禁止与原密码相同）、JWT 吊销（jti 黑名单）与改密/改角色失效（tokenVersion）、注册默认无部门（管理员分配后才可访问部门库）、种子账号仅 local 创建、登录失败锁定、上传 magic bytes 嗅探 + `.docx` Zip Bomb 防护（条目数 ≤ 500、解压体积 ≤ 50MB）与解析上限、MCP API Key 上限/过期/改密吊销、CORS 白名单、安全响应头、回答渲染防 XSS、prod 密钥 fail-fast、错误不外泄

## 测试

```bash
mvn test                                   # 后端 82 个用例
cd frontend && npm run typecheck && npm run lint && npm test && npm run build
```

后端覆盖切分、BM25、余弦、RRF、权限隔离、拒答、引用、MCP 协议与越权、评估计算、token 统计、文档解析、JWT 吊销与限流；前端 Vitest 39 个用例。标注集评估实测：47 条用例命中率、Top1、MRR、引用准确率、拒答 Precision/Recall 均为 100%（34 条应答全命中、13 条应拒答全拒答，含强口语改写与近域拒答）。

## 已知限制（诚实说明）

- local 模式 embedding 为确定性词袋哈希向量（真实余弦检索，非语义模型），生成为抽取式拼装；配置 `LLM_API_KEY` 后生成走真实大模型，embedding 切换真实模型需同步调整 pgvector 维度并全量重向量化
- prod 已接线 pgvector 近邻 SQL 召回（带部门权限过滤，失败自动降级内存余弦）与 Redis 问答缓存（失败降级本地 LRU）；完整 prod 中间件链路需在部署机通过 `docker compose` 验证
- 限流与会话记忆为进程内实现（会话消息落库）；问答缓存 prod 走 Redis、local 走有界 LRU
- SSE 为生成完成后逐段推送；接入真实模型时可切换为模型逐 token 流式
- 评估集为种子标注集，指标反映当前种子文档上的表现，不代表真实企业语料效果

## 生产演进路线

| 维度 | 当前实现 | 规模化/生产推荐升级 |
|---|---|---|
| 向量与重排序 | local 词袋哈希 384 维 + BM25 + RRF；prod 接线 pgvector HNSW | 切换 `text-embedding-3-small` / `bge-m3` 语义向量 + Cross-Encoder Reranker（如 `bge-reranker`） |
| 流式输出 | 生成后按句分段 SSE 推送 | 接入 LangChain4j `StreamingChatModel` 实现真实逐 token 流式 + 首字延迟（TTFT）监控 |
| 权限粒度 | 部门 + 角色级隔离（检索候选集过滤） | 扩展文档级 ACL / 标签矩阵 + 与企业微信/钉钉/OIDC 单点登录同步 |
| 限流与缓存 | 进程内 `ConcurrentHashMap.compute` 原子滑动窗口；缓存 prod 走 Redis + `SCAN` | 限流迁移 Redis Lua 统一多实例配额，增加语义缓存降低重复 LLM 费用 |
| 可观测性与评测 | 管理看板 + 审计表 + 47 条标注集自动评估 | 接入 OpenTelemetry + Prometheus（Recall@K / Faithfulness / Ragas）与 CI 回归门禁 |
