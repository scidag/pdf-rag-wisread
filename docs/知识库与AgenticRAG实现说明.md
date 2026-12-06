# 智阅 Wisread — 知识库管理与 Agentic RAG 实现说明

> 调研时间：2026-11-05。本文梳理知识库模块（管理、索引流水线、前端）与 Agentic RAG（编排器、评估器、配置）的实现方式与关键代码位置。

---

## 一、整体架构

```
┌─────────── 前端 (Next.js) ───────────┐
│  知识库管理页 / KnowledgeBaseSelector  │
└──────────────┬───────────────────────┘
               │ REST /api/v1/knowledge-bases...
┌──────────────▼──────────── backend (Spring Boot) ──────────────┐
│ KnowledgeBaseController ──── KnowledgeDocumentController        │
│        │                                │                        │
│ KnowledgeBaseServiceImpl       KnowledgeDocumentProcessingServiceImpl
│ （状态机 DRAFT/PROCESSING/     （异步流水线 @Async：MinIO 取件 →  │
│   ACTIVE/ARCHIVED + 派生状态）    解析 → 分块 → embedding → 写入）│
│        │                                │                        │
│        │                    KnowledgeVectorIndexingServiceImpl    │
│        │                    （pgvector：knowledge_chunks 表）      │
│        │                                                        │
│ ChatServiceImpl（绑库问答）──┐                                    │
│ KnowledgeRetrievalTestServiceImpl（检索测试端点）                  │
│        └────────────┴──▶ KnowledgeRagOrchestratorImpl           │
│                              │  检索 → 评估 →（改写→embed→补检）   │
│                              ▼                                  │
│                    KnowledgeRetrievalPipeline（唯一过滤口径）     │
└─────────────────────────────────────────────────────────────────┘
```

**核心设计原则**：Chat 绑库问答与检索测试端点共用唯一入口（`KnowledgeRagOrchestrator.orchestrate`）与唯一过滤口径（`KnowledgeRetrievalPipeline.filterAndTruncate`），防止行为漂移。

---

## 二、知识库管理模块

### 2.1 数据模型

| 表 / 实体 | 说明 |
|---|---|
| `knowledge_bases`（[KnowledgeBase.java](file:///E:/AI%20code/智阅/backend/src/main/java/com/wisread/entity/KnowledgeBase.java)） | 状态机 `DRAFT / PROCESSING / ACTIVE / ARCHIVED`，含 `agentEnabled`（库级 Agentic RAG 开关）、`topK`、`similarityThreshold`、`rerankEnabled`、`rerankK` 等检索配置 |
| `knowledge_documents`（[KnowledgeDocument.java](file:///E:/AI%20code/智阅/backend/src/main/java/com/wisread/entity/KnowledgeDocument.java)） | 状态机 `UPLOADED / PROCESSING / INDEXED / FAILED`，含 `retryCount`、`errorMessage`、`pageCount`、`tokenCount`、`embeddingModelVersion` |
| `knowledge_chunks` | 向量切片表，字段含 `knowledge_base_id / user_id / chunk_index / content / embedding(1024维) / embedding_model_version` |

### 2.2 REST API

- [KnowledgeBaseController.java](file:///E:/AI%20code/智阅/backend/src/main/java/com/wisread/controller/KnowledgeBaseController.java)：基础路径 `/api/v1/knowledge-bases`
  - `POST /` 创建（初始状态 `DRAFT`）、`GET /` 列表、`GET /deleted` 回收站、`GET/PUT /{id}` 详情/更新
  - `POST /{id}/publish` 发布、`POST /{id}/archive` 归档、`POST /{id}/unarchive` 恢复、`DELETE /{id}` 删除、`POST /batch-delete` 批量删除
  - `GET/PUT /{id}/retrieval-config` 检索配置（topK / 阈值 / rerank）
  - `POST /{id}/retrieval-test` 检索测试端点（RAG 全链路演练，`KnowledgeRetrievalTestServiceImpl`）
- [KnowledgeDocumentController.java](file:///E:/AI%20code/智阅/backend/src/main/java/com/wisread/controller/KnowledgeDocumentController.java)：`/knowledge-bases/{kbId}/documents` 上传、列表、重新解析、删除，`/knowledge-documents/{id}` 详情，切片分页查询

### 2.3 状态机与派生状态

实现在 [KnowledgeBaseServiceImpl.java](file:///E:/AI%20code/智阅/backend/src/main/java/com/wisread/service/impl/KnowledgeBaseServiceImpl.java)：

- `publish`：`DRAFT/PROCESSING → ACTIVE`（兼容处理中发布）
- `archive`：`ACTIVE/DRAFT → ARCHIVED`，**禁止处理中的知识库归档**
- **派生状态**（`refreshDerivedStatus`，L263-L318）：文档级状态变化时自动推导知识库状态——
  - 无文档 → `DRAFT`
  - 存在未索引完的文档 → `PROCESSING`
  - 全部文档索引完成 → `DRAFT/PROCESSING → ACTIVE`（解决了"全部文档索引完成后知识库永久卡在处理中"的问题）

### 2.4 文档索引流水线

实现在 [KnowledgeDocumentProcessingServiceImpl.java](file:///E:/AI%20code/智阅/backend/src/main/java/com/wisread/service/impl/KnowledgeDocumentProcessingServiceImpl.java)，`@Async("documentTaskExecutor")` 异步执行（L114-L188）：

1. **CAS 抢占**：`claimProcessing` 原子置 `UPLOADED → PROCESSING`，防止并发重复处理
2. **幂等清理**：删除旧向量（`deleteByDocumentId`），避免重试后残留脏数据
3. **MinIO 取件**：`minioStorageService.getObject(fileKey)` 取回原始字节
4. **解析**：`documentParsingService.parse` 抽取带页码定位的片段；全空文本视为扫描件直接失败（422）
5. **分块**：逐页 `chunkingService.splitPage`，全局 `nextChunkIndex` 保持块序连续，累计 token
6. **token 上限校验**：超过 500,000 token 直接失败，避免成本失控
7. **批量 embedding**：`embeddingService.embed(texts, userId)`（DashScope，1024 维，内部计量用量）
8. **向量写入**：`saveChunks` 逐条 INSERT 到 `knowledge_chunks`
9. **状态推进**：回写页数/token 数/embedding 版本，`→ INDEXED`，刷新知识库派生状态

**失败重试**（`handleFailure`，L199-L220）：首次失败清理已写向量、回退 `PROCESSING → UPLOADED` 立即重试一次；重试仍失败置 `FAILED` 并保留错误信息供前端展示。每次状态变化都打结构化日志（开始/完成/重试 WARN/最终失败 ERROR）。

### 2.5 向量存储

实现在 [KnowledgeVectorIndexingServiceImpl.java](file:///E:/AI%20code/智阅/backend/src/main/java/com/wisread/service/impl/KnowledgeVectorIndexingServiceImpl.java)：

- PostgreSQL + **pgvector**，独立表 `knowledge_chunks`（与原有项目文档检索隔离）
- 检索 SQL：`knowledge_chunks JOIN knowledge_documents`，按 `user_id / knowledge_base_id / status='INDEXED'` 三级过滤，`<=>` 余弦距离排序 `LIMIT topK`
- Embedding：DashScope，模型配置见 [application.yml](file:///E:/AI%20code/智阅/backend/src/main/resources/application.yml)（维度 `1024`）

---

## 三、Agentic RAG

### 3.1 设计要点

- **不引入外部 Agent 框架**（如 LangChain4j），纯 Java 有界循环 + 现有 ChatModel/EmbeddingService
- **轮次硬上限**：`MAX_RETRIEVAL_ROUNDS = 2`（首轮 + 1 次补检），见 [KnowledgeRagOrchestratorImpl.java](file:///E:/AI%20code/智阅/backend/src/main/java/com/wisread/service/impl/KnowledgeRagOrchestratorImpl.java) L59
- **统一入口**：`orchestrate()` 被 [ChatServiceImpl.java](file:///E:/AI%20code/智阅/backend/src/main/java/com/wisread/service/impl/ChatServiceImpl.java)（绑库问答，L400）与 [KnowledgeRetrievalTestServiceImpl.java](file:///E:/AI%20code/智阅/backend/src/main/java/com/wisread/service/impl/KnowledgeRetrievalTestServiceImpl.java)（检索测试端点，L108）共用
- **补检发生在生成信号量之前**：不阻塞其他请求的对话生成，负载由独立并发护栏约束

### 3.2 编排流程（`orchestrate`，L111-L232）

```
orchestrate(query, queryEmbedding, knowledgeBase, userId)
  │
  ├─ 首轮检索：复用调用方向量（不重复 embed），统一管线召回 + filterAndTruncate
  │
  ├─ 开关检查：全局总闸 && 库级 agentEnabled，任一关闭 → 直接透传单轮结果（不跑评估器）
  │
  ├─ 评估充分性（HeuristicKnowledgeRetrievalGrader）
  │    ├─ 评估器异常 → 按充分处理，记 grader_error 降级
  │    ├─ SUFFICIENT → 返回首轮结果（1 轮）
  │    ├─ SMALL_CORPUS → 小库豁免，跳过补检（豁免 ≠ 充分）
  │    └─ LOW_HITS / WEAK_TOP_HIT / NO_HITS → 进入补检
  │
  ├─ 补检并发护栏：Semaphore 非阻塞 tryAcquire，超限立即降级（不排队等待）
  │
  └─ 补检三阶段（统一 deadline 预算，默认 8000ms，单调时钟共享剩余预算）：
       阶段1 查询改写（rewriteForRetry；PASSTHROUGH/INVALID → 直接结束补检）
       阶段2 改写文本二次 embed（计入用量）
       阶段3 统一管线补检（独立过 filterAndTruncate，无旁路）
       → 合并去重（chunkId 查重，保留距离更小者）
       → 首轮保底配额：ceil(capK/2) 席保底给首轮，剩余按距离升序取补检新增
       → 输出 RetrievalOutcome（轮次数 + 每轮迭代明细）
```

**降级决策表**：所有异常路径（评估异常、改写异常/透传、embed 失败、检索失败、预算耗尽、并发护栏超限）都收敛为返回首轮单轮结果并打 `agent_retry_skipped_total{reason=...}` 指标——**Agentic 补检失败绝不导致问答失败**。

**预算控制**（`executeStage`，L238-L253）：每阶段执行前检查剩余预算，执行中 `future.get(remaining)` 超时即 `cancel(true)` 中断底层调用，请求线程按时返回。

**关键不变式**（类注释 L38-L51）：
- 所有轮次召回都过 `KnowledgeRetrievalPipeline#filterAndTruncate`，编排器不复制第二套过滤逻辑
- 首轮复用调用方已算好的向量；补检 embed 由 EmbeddingService 内部计量
- 合并池包含首轮全部片段，最终 Prompt 注入首轮保底 `ceil(K/2)` 席，Prompt 长度相对单轮 RAG 不劣化

### 3.3 充分性评估器

接口 [KnowledgeRetrievalGrader.java](file:///E:/AI%20code/智阅/backend/src/main/java/com/wisread/service/KnowledgeRetrievalGrader.java)，当前实现为启发式 [HeuristicKnowledgeRetrievalGrader.java](file:///E:/AI%20code/智阅/backend/src/main/java/com/wisread/service/impl/HeuristicKnowledgeRetrievalGrader.java)（LLM 评估器为预留位，同接口）：

判定顺序（固定）：

| 顺序 | 原因 | 条件 | 结果 |
|---|---|---|---|
| 1 | `NO_HITS` | 候选为空 | 不充分（补检） |
| 2 | `SMALL_CORPUS` | 库内已索引 chunk 总数 ≤ L | 豁免跳过补检 |
| 3 | `LOW_HITS` | 候选数 < L（L 上限默认 3） | 不充分（补检） |
| 4 | `WEAK_TOP_HIT` | top1 相似度 < 弱命中线 | 不充分（补检） |
| 5 | `SUFFICIENT` | — | 充分 |

`resolveSingleRoundCap`（L43-L47）：单轮口径上限 K = rerank 启用时取 `rerankK`，否则取 `topK`。

### 3.4 检索管线（唯一过滤口径）

[KnowledgeRetrievalPipeline.java](file:///E:/AI%20code/智阅/backend/src/main/java/com/wisread/service/impl/KnowledgeRetrievalPipeline.java) 是静态工具类，Chat 问答与检索测试共用：

1. `resolveTopK`：知识库配置优先，未配置回退 `fallbackTopK`
2. **阈值过滤**：余弦距离 = 1 - 余弦相似度；`distance > 1 - similarityThreshold` 丢弃；阈值未配置（null）时不过滤；过滤前后条数打 INFO 日志
3. **rerank 截断**：`rerankEnabled=true` 且 `rerankK < 命中数` 时截前 rerankK 条（当前 rerank 为占位实现，仅截断不重排）

### 3.5 配置项

[application.yml](file:///E:/AI%20code/智阅/backend/src/main/resources/application.yml) L111-L120：

```yaml
wisread:
  knowledge:
    agent:
      enabled: true            # Agentic RAG 全局总闸（启动期生效，发版级保险丝）
      retry-budget-ms: 8000    # 补检统一 deadline（毫秒）
      retry-concurrency: 8     # 补检独立并发护栏许可数
      fallback-top-k: 10       # 库未配置 topK 时的回退默认值
      grader:
        low-hits-min: 3        # LOW_HITS 下限 L
        weak-top-margin: 0.05  # 弱命中余量
        weak-top-absolute: 0.5 # 未配置阈值时的绝对兜底线
```

**开关模式**：全局总闸（`@Value` 启动期读取）**与** 库级 `agentEnabled` 字段双重控制，任一关闭即回落单轮 RAG。发版级回退只需改全局配置。

### 3.6 可观测性

- Micrometer 指标：`agent_retry_total`（补检次数）、`agent_retry_skipped_total{reason}`（降级原因分布）、`agent_retry_duration`（补检耗时）、`agent_insufficient_final_total`（补检后仍不充分的观测值）
- 结构化日志：首轮/第 2 轮充分性与命中数、降级原因（WARN）、异常堆栈（ERROR），traceId 由 MDC 自动携带

---

## 四、前端实现

### 4.1 知识库选择器

[KnowledgeBaseSelector.tsx](file:///E:/AI%20code/智阅/frontend/components/KnowledgeBaseSelector.tsx)：

- 状态展示映射（L15-L35）：`DRAFT/PROCESSING/ACTIVE/ARCHIVED` 对应中文标签与样式
- 选择逻辑（L124-L147）：
  - 已归档（`ARCHIVED`）库直接从可选项过滤
  - **`PROCESSING` 状态的库禁止选择**（尚未完成索引，选中也无法检索），已绑定到当前会话的处理中知识库除外
  - 未选择时提示"未选择知识库，将使用项目文档回答"，与原有对话项目的文档检索互不干扰

### 4.2 模块隔离原则

- 知识库模块使用全新独立代码实现，**不修改原有项目的文档上传/管理逻辑**
- 原有对话项目保留完整的文档上传管理功能，知识库入口作为独立功能模块
- 前端 UI 以 `prototypes/knowledge-base-prototype/index.html` 原型为基线实现，设计令牌与交互动效保持一致

---

## 五、关键文件索引

| 模块 | 文件 |
|---|---|
| Agentic RAG 编排器 | [KnowledgeRagOrchestratorImpl.java](file:///E:/AI%20code/智阅/backend/src/main/java/com/wisread/service/impl/KnowledgeRagOrchestratorImpl.java) |
| 充分性评估器（接口/启发式实现） | [KnowledgeRetrievalGrader.java](file:///E:/AI%20code/智阅/backend/src/main/java/com/wisread/service/KnowledgeRetrievalGrader.java) / [HeuristicKnowledgeRetrievalGrader.java](file:///E:/AI%20code/智阅/backend/src/main/java/com/wisread/service/impl/HeuristicKnowledgeRetrievalGrader.java) |
| 检索管线（唯一过滤口径） | [KnowledgeRetrievalPipeline.java](file:///E:/AI%20code/智阅/backend/src/main/java/com/wisread/service/impl/KnowledgeRetrievalPipeline.java) |
| 知识库服务（状态机） | [KnowledgeBaseServiceImpl.java](file:///E:/AI%20code/智阅/backend/src/main/java/com/wisread/service/impl/KnowledgeBaseServiceImpl.java) |
| 文档索引流水线 | [KnowledgeDocumentProcessingServiceImpl.java](file:///E:/AI%20code/智阅/backend/src/main/java/com/wisread/service/impl/KnowledgeDocumentProcessingServiceImpl.java) |
| 向量存储（pgvector） | [KnowledgeVectorIndexingServiceImpl.java](file:///E:/AI%20code/智阅/backend/src/main/java/com/wisread/service/impl/KnowledgeVectorIndexingServiceImpl.java) |
| 知识库 / 文档 Controller | [KnowledgeBaseController.java](file:///E:/AI%20code/智阅/backend/src/main/java/com/wisread/controller/KnowledgeBaseController.java) / [KnowledgeDocumentController.java](file:///E:/AI%20code/智阅/backend/src/main/java/com/wisread/controller/KnowledgeDocumentController.java) |
| 前端选择器 | [KnowledgeBaseSelector.tsx](file:///E:/AI%20code/智阅/frontend/components/KnowledgeBaseSelector.tsx) |
| 配置 | [application.yml](file:///E:/AI%20code/智阅/backend/src/main/resources/application.yml) |
| 设计方案（阶段 1） | [2026-10-19-knowledge-base-agentic-rag-phase1.md](file:///E:/AI%20code/智阅/docs/superpowers/plans/2026-10-19-knowledge-base-agentic-rag-phase1.md) |
