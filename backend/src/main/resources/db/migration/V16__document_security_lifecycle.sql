-- =====================================================================
-- V16：文档安全元数据与软删除（SaaS 阶段三，需求文档 13.2 / 13.3）
--   13.2 安全元数据：source_type（本期仅 USER_UPLOAD）、trust_level（本期默认 1）、
--        uploaded_by（上传用户，回填 = user_id）
--   13.3 软删除：documents.deleted_at；DELETED 状态语义——文档行保留
--        （历史 answer_sources 引用可追溯），chunk/MinIO/缓存即时清理，
--        软删除文档不再参与检索与重试
-- =====================================================================

-- ---------- 13.2 文档安全元数据 ----------
ALTER TABLE documents ADD COLUMN source_type  VARCHAR(20) NOT NULL DEFAULT 'USER_UPLOAD';
ALTER TABLE documents ADD COLUMN trust_level  SMALLINT   NOT NULL DEFAULT 1;
ALTER TABLE documents ADD COLUMN uploaded_by  BIGINT;

COMMENT ON COLUMN documents.source_type IS '来源类型（需求 13.2）：本期仅 USER_UPLOAD';
COMMENT ON COLUMN documents.trust_level IS '信任等级（需求 13.2）：本期默认 1';
COMMENT ON COLUMN documents.uploaded_by IS '上传用户（需求 13.2）：显式安全元数据，与 user_id 同值';

UPDATE documents SET uploaded_by = user_id WHERE uploaded_by IS NULL;

-- ---------- 13.3 软删除 ----------
ALTER TABLE documents ADD COLUMN deleted_at TIMESTAMP;

COMMENT ON COLUMN documents.deleted_at IS '软删除时间（需求 13.3）：非空即视为已删除，行保留用于历史引用溯源';

-- 存量数据无软删除记录（新建列默认全为 NULL）

-- 活跃文档按项目过滤的常用索引（软删除行不进索引，列表/计数查询高效）
CREATE INDEX idx_documents_project_active ON documents (project_id) WHERE deleted_at IS NULL;
