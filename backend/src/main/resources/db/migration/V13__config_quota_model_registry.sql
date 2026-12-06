-- =====================================================================
-- V13：阶段二——多级配置中心 + 配额引擎 + 模型注册表
--   1) 配置三表：platform_config / tenant_config / resource_config（文档 4.3）
--   2) config_change_logs 配置变更审计（敏感值脱敏由服务层保证）
--   3) quota_defs 八项配额定义（文档 10.2：STOCK 存量 / MONTHLY 月度）
--   4) usage_logs 扩展计量列（文档 10.3：token_type / request_id / kb 归属）
--   5) model_registry 模型注册表（A12/A13 白名单、单价、维度兼容性）
--   6) platform_config 种子数据：A1~A19 默认值与平台护栏（文档 5.1 总表）
-- 运行时读取一律走 ConfigService（文档 4.4），业务代码禁止直读写死参数。
-- =====================================================================

-- ---------- 1. 配置三表 ----------
CREATE TABLE platform_config (
    id            BIGSERIAL    PRIMARY KEY,
    config_key    VARCHAR(100) NOT NULL UNIQUE,
    config_value  JSONB,                         -- 当前平台生效值；NULL = 用 default_value
    value_type    VARCHAR(20)  NOT NULL,         -- LONG / DOUBLE / BOOLEAN / STRING / JSON
    default_value JSONB,                         -- 平台默认值（业务内置兜底的来源）
    min_value     JSONB,                         -- 平台护栏下限
    max_value     JSONB,                         -- 平台护栏上限
    enabled       BOOLEAN      NOT NULL DEFAULT TRUE,
    version       BIGINT       NOT NULL DEFAULT 1,
    updated_by    BIGINT,
    created_at    TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at    TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP
);

COMMENT ON TABLE  platform_config       IS '平台级配置：默认值、护栏（min/max）、启用状态，租户覆盖的基准层';
COMMENT ON COLUMN platform_config.value_type IS 'LONG/DOUBLE/BOOLEAN/STRING/JSON';
COMMENT ON COLUMN platform_config.version IS '递增版本号，pub/sub 失效广播携带';

CREATE TABLE tenant_config (
    id           BIGSERIAL    PRIMARY KEY,
    tenant_id    BIGINT       NOT NULL REFERENCES tenants(id) ON DELETE CASCADE,
    config_key   VARCHAR(100) NOT NULL,
    config_value JSONB,                        -- 租户覆盖值；NULL 行不存在即回退平台
    enabled      BOOLEAN      NOT NULL DEFAULT TRUE,
    version      BIGINT       NOT NULL DEFAULT 1,
    updated_by   BIGINT,
    created_at   TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at   TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uq_tenant_config UNIQUE (tenant_id, config_key)
);

COMMENT ON TABLE tenant_config IS '租户级配置覆盖：仅覆盖该项配置声明支持 Tenant 层级的键';

CREATE TABLE resource_config (
    id            BIGSERIAL    PRIMARY KEY,
    tenant_id     BIGINT       NOT NULL REFERENCES tenants(id) ON DELETE CASCADE,
    workspace_id  BIGINT       NOT NULL REFERENCES workspaces(id) ON DELETE CASCADE,
    resource_type VARCHAR(20)  NOT NULL,        -- KB / PROJECT
    resource_id   BIGINT       NOT NULL,
    config_key    VARCHAR(100) NOT NULL,
    config_value  JSONB,
    version       BIGINT       NOT NULL DEFAULT 1,
    updated_by    BIGINT,
    created_at    TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at    TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uq_resource_config UNIQUE (tenant_id, workspace_id, resource_type, resource_id, config_key),
    CONSTRAINT ck_resource_config_type CHECK (resource_type IN ('KB', 'PROJECT'))
);

COMMENT ON TABLE  resource_config                   IS '资源级配置覆盖（KB / Project 统一表，文档 4.3）';
COMMENT ON COLUMN resource_config.resource_type     IS 'KB=知识库 / PROJECT=项目';
COMMENT ON COLUMN resource_config.resource_id       IS 'knowledge_bases.id 或 projects.id（无外键，按类型区分）';

CREATE INDEX idx_tenant_config_tenant   ON tenant_config (tenant_id);
CREATE INDEX idx_resource_config_lookup ON resource_config (tenant_id, workspace_id, resource_type, resource_id);

-- ---------- 2. 配置变更审计 ----------
CREATE TABLE config_change_logs (
    id            BIGSERIAL    PRIMARY KEY,
    config_level  VARCHAR(20)  NOT NULL,        -- PLATFORM / TENANT / RESOURCE
    tenant_id     BIGINT,
    workspace_id  BIGINT,
    resource_type VARCHAR(20),
    resource_id   BIGINT,
    config_key    VARCHAR(100) NOT NULL,
    old_value     JSONB,                         -- 敏感值（Prompt/密钥）服务层脱敏后写入
    new_value     JSONB,
    operator_id   BIGINT,
    change_reason VARCHAR(500),
    changed_at    TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT ck_config_change_level CHECK (config_level IN ('PLATFORM', 'TENANT', 'RESOURCE'))
);

COMMENT ON TABLE config_change_logs IS '配置变更审计：三层级统一记录，Prompt 等敏感配置不得明文入库';

CREATE INDEX idx_config_change_logs_key ON config_change_logs (config_key, changed_at);
CREATE INDEX idx_config_change_logs_tenant ON config_change_logs (tenant_id, changed_at);

-- ---------- 3. 配额定义（文档 10.2） ----------
CREATE TABLE quota_defs (
    id           BIGSERIAL    PRIMARY KEY,
    tenant_id    BIGINT       NOT NULL REFERENCES tenants(id) ON DELETE CASCADE,
    workspace_id BIGINT       REFERENCES workspaces(id) ON DELETE CASCADE, -- NULL = Tenant 总额度
    quota_key    VARCHAR(50)  NOT NULL,        -- workspace_count/kb_count/project_count/document_count/chunk_count/storage_bytes/question_count/llm_tokens/embedding_tokens
    limit_value  BIGINT       NOT NULL,
    period       VARCHAR(10)  NOT NULL,        -- STOCK 存量水位 / MONTHLY 自然月
    enabled      BOOLEAN      NOT NULL DEFAULT TRUE,
    created_at   TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at   TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT ck_quota_period CHECK (period IN ('STOCK', 'MONTHLY'))
);

COMMENT ON TABLE  quota_defs            IS '配额定义：Workspace 级（workspace_id 非空）与 Tenant 总额度同时校验，任一超限即拒绝';
COMMENT ON COLUMN quota_defs.quota_key  IS 'token_count 拆分为 llm_tokens 与 embedding_tokens 分别设限';
COMMENT ON COLUMN quota_defs.period     IS 'STOCK=当前有效量实时水位（删除即释放）/ MONTHLY=自然月重置';

-- workspace_id NULL 不参与唯一约束，用表达式索引实现「Tenant 总额度 + Workspace 级」各自唯一
CREATE UNIQUE INDEX uq_quota_defs ON quota_defs (tenant_id, COALESCE(workspace_id, 0), quota_key);
CREATE INDEX idx_quota_defs_tenant ON quota_defs (tenant_id);

-- ---------- 4. usage_logs 计量扩展（文档 10.3） ----------
ALTER TABLE usage_logs ADD COLUMN token_type        VARCHAR(20);  -- LLM / EMBEDDING（存量行为 NULL，服务层回退推断）
ALTER TABLE usage_logs ADD COLUMN knowledge_base_id BIGINT;       -- 知识库链归属（可空）
ALTER TABLE usage_logs ADD COLUMN project_id        BIGINT;       -- 项目链归属（可空）
ALTER TABLE usage_logs ADD COLUMN request_id        VARCHAR(64);  -- 链路关联（traceId）

COMMENT ON COLUMN usage_logs.token_type IS 'LLM / EMBEDDING；问答、改写、Embedding 全链路必须携带归属信息';
COMMENT ON COLUMN usage_logs.request_id IS '关联 traceId，便于对账与排障';

-- 月度配额聚合（自然月统计当前周期用量）
CREATE INDEX idx_usage_logs_monthly ON usage_logs (tenant_id, token_type, created_at);
CREATE INDEX idx_usage_logs_ws_time ON usage_logs (tenant_id, workspace_id, created_at);

-- ---------- 5. 模型注册表（A12 / A13 / A19 平台白名单与单价） ----------
CREATE TABLE model_registry (
    id            BIGSERIAL     PRIMARY KEY,
    model_type    VARCHAR(20)   NOT NULL,       -- CHAT / EMBEDDING
    provider      VARCHAR(50)   NOT NULL,       -- dashscope / openai 兼容等
    model_name    VARCHAR(100)  NOT NULL,
    dimensions    INT,                          -- EMBEDDING 专用：向量维度，须与目标列 VECTOR(n) 一致
    price_input   NUMERIC(12,6),                -- 每 1K token 输入单价（平台配置，成本核算用）
    price_output  NUMERIC(12,6),                -- 每 1K token 输出单价（EMBEDDING 为 NULL）
    max_context   INT,                          -- 上下文窗口（可空）
    enabled       BOOLEAN       NOT NULL DEFAULT TRUE,   -- 平台白名单开关：租户只能选 enabled 的模型
    created_at    TIMESTAMP     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at    TIMESTAMP     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uq_model_registry UNIQUE (model_type, model_name)
);

COMMENT ON TABLE  model_registry            IS '模型注册表：平台维护白名单与单价；A13 切换模型必须校验维度兼容性';
COMMENT ON COLUMN model_registry.dimensions IS '与 document_chunks/knowledge_chunks 的 VECTOR(n) 维度一致才允许启用';

-- ---------- 6. 种子数据：平台默认配置（A1~A19，文档 5.1 总表） ----------
-- 覆盖层级与业务内置兜底在代码 ConfigKeyRegistry 中声明（含 A14/A15/A16 的现有默认 Prompt）。
INSERT INTO platform_config (config_key, value_type, default_value, min_value, max_value) VALUES
    -- A1 单文件大小上限：1MB ~ 100MB，平台可调整上限
    ('a1_upload_file_max_bytes', 'LONG', '104857600', '1048576', '104857600'),
    -- A2 每项目文档数上限：1 ~ 平台允许上限
    ('a2_project_document_limit', 'LONG', '5', '1', '1000'),
    -- A3 单文档 Token 上限：10000 ~ 500000
    ('a3_document_token_limit', 'LONG', '500000', '10000', '500000'),
    -- A4 失败自动重试次数：0 ~ 5
    ('a4_auto_retry_limit', 'LONG', '2', '0', '5'),
    -- A5 分块与解析参数
    ('a5_chunking_params', 'JSON',
     '{"minChars":300,"maxChars":512,"overlap":80,"targetTokens":350,"maxUnits":120}',
     '{"minChars":100,"maxChars":128,"overlap":0,"targetTokens":100,"maxUnits":10}',
     '{"minChars":1000,"maxChars":2048,"overlap":512,"targetTokens":1000,"maxUnits":1000}'),
    -- A6 检索 topK：1 ~ 50
    ('a6_retrieval_top_k', 'LONG', '10', '1', '50'),
    -- A7 相似度阈值：0 ~ 1
    ('a7_similarity_threshold', 'DOUBLE', '0.65', '0', '1'),
    -- A8 Rerank 开关与截断数（截断 1~20，受平台能力限制）
    ('a8_rerank_params', 'JSON', '{"enabled":true,"topN":3}', NULL, '{"topN":20}'),
    -- A9 Agentic RAG 开关与参数（受平台护栏限制）
    ('a9_agentic_params', 'JSON',
     '{"enabled":true,"maxRounds":2,"budgetMs":8000,"concurrency":8,"fallbackTopK":10}',
     '{"maxRounds":1,"budgetMs":1000,"concurrency":1,"fallbackTopK":1}',
     '{"maxRounds":5,"budgetMs":30000,"concurrency":32,"fallbackTopK":50}'),
    -- A10 检索充分性评估阈值
    ('a10_sufficiency_params', 'JSON',
     '{"lowHitsMin":3,"weakTopMargin":0.05,"weakTopAbsolute":0.5}', NULL, NULL),
    -- A11 用户记忆参数
    ('a11_memory_params', 'JSON',
     '{"enabled":true,"injectTopK":3,"injectMinSimilarity":0.55,"dedupSimilarity":0.92,"maxMemoriesPerUser":200,"extractEnabled":true}',
     NULL, '{"injectTopK":20,"maxMemoriesPerUser":1000}'),
    -- A12 Chat 模型与温度（模型必须在 model_registry 白名单内；temperature 0~2）
    ('a12_chat_model', 'JSON', '{"model":"qwen3.7-max-2026-06-08","temperature":0.7}', NULL, '{"temperature":2}'),
    -- A13 Embedding 模型与维度（切换需重建索引，走影子重建流程）
    ('a13_embedding_model', 'JSON', '{"model":"qwen3.7-text-embedding-flash","dimensions":1024}', NULL, NULL),
    -- A14 回答 Prompt：默认值 NULL = 代码内置默认 Prompt 兜底
    ('a14_answer_prompt', 'JSON', NULL, NULL, NULL),
    -- A15 记忆提取 Prompt 与触发参数
    ('a15_memory_extract_params', 'JSON', NULL, NULL, NULL),
    -- A16 查询改写 Prompt
    ('a16_rewrite_prompt', 'JSON', NULL, NULL, NULL),
    -- A17 引用片段长度：40 ~ 500
    ('a17_citation_snippet_length', 'LONG', '120', '40', '500'),
    -- A18 文件类型白名单（平台允许类型的子集）
    ('a18_upload_file_types', 'JSON', '["pdf","docx","xlsx","txt","md"]', NULL, '["pdf","docx","doc","xls","xlsx","ppt","pptx","txt","md","csv","html"]'),
    -- A19 Embedding 批量大小：平台为主，租户只读/受限
    ('a19_embedding_batch_size', 'LONG', '20', '1', '64');

-- ---------- 7. 种子数据：模型注册表（与 application.yml 现状一致） ----------
INSERT INTO model_registry (model_type, provider, model_name, dimensions, price_input, price_output, enabled) VALUES
    ('CHAT',      'dashscope', 'qwen3.7-max-2026-06-08',        NULL, 0.0024, 0.0096, TRUE),
    ('EMBEDDING', 'dashscope', 'qwen3.7-text-embedding-flash',  1024, 0.0005, NULL,   TRUE);
