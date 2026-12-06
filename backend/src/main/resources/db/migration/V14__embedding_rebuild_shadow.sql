-- =====================================================================
-- V14：A13 Embedding 模型切换——影子重建（需求文档 5.14）
--   1) document_chunks / knowledge_chunks 增加 embedding_shadow 影子列：
--      重建期间旧向量（embedding 列）持续可检索，新向量写入影子列；
--      全量生成并校验通过后，在单个事务内完成「切换版本 + 旧向量清理」；
--      任何一步失败，旧版本继续服务、影子向量整体废弃（原子性保证）。
--   2) embedding_rebuild_jobs 重建任务表：记录切换范围、进度与状态机
--      （PENDING → RUNNING → SWITCHING → COMPLETED / FAILED / CANCELLED）。
--   本期交付边界（文档 5.14）：仅支持同维度模型切换；异维度模型在切换校验阶段
--   直接拒绝（兼容性校验 + 拒绝机制），异维度向量存储扩展待专项设计。
-- =====================================================================

-- ---------- 1. 影子向量列（与现列同维度 VECTOR(1024)，可空） ----------
ALTER TABLE document_chunks  ADD COLUMN embedding_shadow VECTOR(1024);
ALTER TABLE knowledge_chunks ADD COLUMN embedding_shadow VECTOR(1024);

COMMENT ON COLUMN document_chunks.embedding_shadow  IS 'A13 影子重建：目标模型生成的新向量；切换成功后覆盖 embedding 并清空';
COMMENT ON COLUMN knowledge_chunks.embedding_shadow IS 'A13 影子重建：目标模型生成的新向量；切换成功后覆盖 embedding 并清空';

-- ---------- 2. 重建任务表 ----------
CREATE TABLE embedding_rebuild_jobs (
    id                    BIGSERIAL    PRIMARY KEY,
    tenant_id             BIGINT       NOT NULL REFERENCES tenants(id) ON DELETE CASCADE,
    triggered_by          BIGINT       NOT NULL,                -- 发起人 userId（Workspace OWNER）
    old_model             VARCHAR(100) NOT NULL,                -- 切换前生效模型
    target_model          VARCHAR(100) NOT NULL,                -- 目标模型（须在 model_registry 白名单内且同维度）
    target_dimensions     INT          NOT NULL,                -- 目标向量维度（本期必须 = 1024）
    status                VARCHAR(20)  NOT NULL DEFAULT 'PENDING',
    scope_project_chunks  BIGINT       NOT NULL DEFAULT 0,      -- 项目链（document_chunks）待重建数
    scope_kb_chunks       BIGINT       NOT NULL DEFAULT 0,      -- 知识库链（knowledge_chunks）待重建数
    rebuilt_project_chunks BIGINT      NOT NULL DEFAULT 0,
    rebuilt_kb_chunks     BIGINT       NOT NULL DEFAULT 0,
    error_message         VARCHAR(1000),
    started_at            TIMESTAMP,
    switch_at             TIMESTAMP,                            -- 原子切换完成时刻
    completed_at          TIMESTAMP,
    created_at            TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at            TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT ck_rebuild_job_status CHECK (
        status IN ('PENDING', 'RUNNING', 'SWITCHING', 'COMPLETED', 'FAILED', 'CANCELLED'))
);

COMMENT ON TABLE  embedding_rebuild_jobs       IS 'A13 Embedding 影子重建任务：重建期间旧向量持续可检索，切换在单事务内原子生效';
COMMENT ON COLUMN embedding_rebuild_jobs.status IS 'PENDING/RUNNING/SWITCHING/COMPLETED/FAILED/CANCELLED；FAILED 保留影子数据供续传重试';

CREATE INDEX idx_rebuild_jobs_tenant ON embedding_rebuild_jobs (tenant_id, created_at);
