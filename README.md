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

- **知识问答与反馈闭环**：接入 LangChain4j `OpenAiStreamingChatModel` 实现**真实逐 token SSE 流式输出**与首字延迟（TTFT）采集（未配置密钥时自动降级本地抽取式引擎）；引用卡片可展开原文片段、正文 `[n]` 上标联动、多轮会话、无依据明确拒答；支持用户对回答点赞/点踩纠错，管理员一键将点踩样本晋升为 `eval_cases` 回归评估集
- **文档流水线**：PDF / Word(.docx) / Markdown / TXT 上传，异步解析 → 标题/段落感知切分 → 向量化，状态机（排队/解析/切分/向量化/完成/失败）与进度反馈，失败可重试，片段可预览
- **混合召回**：向量余弦 + BM25 关键词双路召回，RRF 融合后特征重排序（融合分 + 标题/章节命中 + 关键词覆盖）
- **权限隔离**：人力资源 / IT / 产品 / 财务四部门知识库 + 公司公开库；检索阶段即按部门过滤，财务薪酬文档对其他部门员工不可见、不可检索
- **MCP 工具服务**：JSON-RPC 2.0 over HTTP（Streamable HTTP），`initialize / tools/list / tools/call`，工具 `search_documents`、`get_department_directory`、`get_document_chunk`；API Key / JWT 鉴权、部门权限、参数校验、调用上限、全量审计
- **Agent 工具层**：LangChain4j `@Tool` 工具注册表，参数校验、单轮调用上限、超时兜底；写操作只引导二次确认，不直接执行
- **成本治理**：token 用量按用户 / 知识库统计与配额、相同问题缓存（带权限维度）、问答与 MCP 限流
- **效果评估与消融对比**：47 条种子标注集（阈值标定）+ **25 条未参与调优的独立留出集（Hold-out Set）**，支持一键评估与 4 路消融对比（`GET /api/eval/ablation`：纯向量 / 纯 BM25 / 混合 RRF / 混合 RRF+特征重排），完整实测报告见 `docs/demo/ablation-eval.md`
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
mvn test                                   # 后端 85 个用例
cd frontend && npm run typecheck && npm run lint && npm test && npm run build
```

后端覆盖切分、BM25、余弦、RRF、4 路消融对比与 25 条独立留出集、权限隔离、拒答、引用、MCP 协议与越权、回答反馈闭环与晋升评估集、评估计算、token 统计、文档解析与 `.docx` Zip Bomb 防护、JWT 吊销、系统组件状态接口与多线程并发滑动窗口限流；前端 Vitest 39 个用例。

### 消融对比、PGVector+Redis 生产实测与 DeepSeek 真流式摘要（完整数据见 `docs/demo/ablation-eval.md`）

| 数据集与模式 | HitRate | Top1 | MRR | 拒答 Precision | 拒答 Recall |
|---|---:|---:|---:|---:|---:|
| 独立留出集(25) · `VECTOR_ONLY` | 80.0% | 66.7% | 0.733 | 75.0% | 90.0% |
| 独立留出集(25) · `BM25_ONLY` | 100.0% | 100.0% | 1.000 | 100.0% | 30.0% |
| 独立留出集(25) · `HYBRID_RRF`（无重排） | 100.0% | 100.0% | 1.000 | 100.0% | 20.0% |
| 独立留出集(25) · `HYBRID_RRF_RERANK`（默认） | **80.0%** | **80.0%** | **0.800** | **76.9%** | **100.0%**（10/10 越权/近域零漏过） |

- **PGVector + Redis 7.2 全栈 Docker Compose 实测**（4 核 Linux，Run `51783189612`，零降级）：20 并发未命中缓存 **189.1 req/s（P50 92.8ms / P95 145.8ms）**；命中 Redis 权限维度缓存 **328.6 req/s（吞吐 +74%，P95 降至 75.4ms，-48%）**，跨部门提问不串缓存且直接拒答；Redis ZSET Lua 滑动窗口限流与 13 步 MCP 协议全链路通过。
- **DeepSeek `deepseek-chat` 真流式实测**：`POST /api/chat/stream` 23~33 次逐 token 推送，首字延迟 **TTFT 181~488 ms**（总耗时 366~602 ms），准确标注 `[1][2]` 引用；跨部门越权提问检索阶段 **1 ms 直接拒答**，零越权泄露、零外部模型计费。

## 已知限制（诚实说明）

- local 模式默认通过 `EmbeddingClient` 降级为确定性 384 维词袋哈希向量（真实余弦检索）；开启 `rag.llm.embedding-enabled=true` 可直接接入 OpenAI 兼容 `/embeddings`（支持 `dimensions=384` Matryoshka 对齐 pgvector）
- `prod` 全栈（PostgreSQL 16 + pgvector HNSW + Redis 7.2 问答缓存与 ZSET Lua 滑动窗口限流）已通过 Docker Compose 自动化全链路实测验证（零降级，见 `docs/demo/ablation-eval.md` 与 `.github/workflows/prod-benchmark.yml`）
- 会话历史持久化落库，问答缓存与限流在 `prod` 统一走 Redis（失败自动降级本地实现）
- 47 条种子集与 **25 条独立留出集**的差异已客观记录在 `docs/demo/ablation-eval.md`（留出集 HitRate 80.0% 客观暴露本地词袋向量在复杂同义表述上的泛化边界，生产开启语义 Embedding + Cross-Encoder Reranker 可进一步提升）

## 生产演进路线

| 维度 | 当前实现 | 规模化/生产推荐升级 |
|---|---|---|
| 向量与重排序 | local 词袋哈希 384 维 + BM25 + RRF；prod 接线 pgvector HNSW | 切换 `text-embedding-3-small` / `bge-m3` 语义向量 + Cross-Encoder Reranker（如 `bge-reranker`） |
| 流式输出 | 已接入 `OpenAiStreamingChatModel` 真实逐 token 流式 + TTFT 采集 | 补充工具调用多步流式事件与前端耗时监控大盘 |
| 权限粒度 | 部门 + 角色级隔离（检索候选集过滤） | 扩展文档级 ACL / 标签矩阵 + 与企业微信/钉钉/OIDC 单点登录同步 |
| 限流与缓存 | `prod` 走 Redis ZSET Lua 滑动窗口限流 + Redis 权限维度缓存（`SCAN` 失效），失败自动降级本地 | 增加语义相似缓存进一步降低重复 LLM 费用 |
| 可观测性与评测 | 管理看板 + 审计表 + 47 条标注集自动评估 | 接入 OpenTelemetry + Prometheus（Recall@K / Faithfulness / Ragas）与 CI 回归门禁 |
