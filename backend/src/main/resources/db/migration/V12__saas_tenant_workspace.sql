-- =====================================================================
-- V12：SaaS 租户模型落地（阶段一）
--   1) Tenant / Workspace / WorkspaceMember 三张主数据表
--   2) users 增加默认 Workspace 指针
--   3) 存量迁移：为每个用户创建 PERSONAL Tenant + PERSONAL Workspace（1:1）+ OWNER 成员
--   4) 业务表全量增加 tenant_id / workspace_id 双字段并回填（服务端以 Workspace 反查 Tenant）
--   5) 向量检索 pre-filter 复合索引（tenant_id, workspace_id, project_id / knowledge_base_id）
-- 归属定稿（需求文档 3.1.1）：配额/治理归 Tenant，资源归属归 Workspace；
-- 业务行 tenant_id 一律由 Workspace 主数据推导。
-- =====================================================================

-- ---------- 1. 租户主数据 ----------
CREATE TABLE tenants (
    id            BIGSERIAL    PRIMARY KEY,
    name          VARCHAR(100) NOT NULL,
    type          VARCHAR(20)  NOT NULL DEFAULT 'PERSONAL', -- PERSONAL（个人）/ TEAM（团队）
    owner_user_id BIGINT       NOT NULL REFERENCES users(id),
    status        SMALLINT     NOT NULL DEFAULT 1,          -- 1 正常 / 0 禁用
    created_at    TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at    TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP
);

COMMENT ON TABLE  tenants       IS 'SaaS 租户：配额、计费、治理的唯一归属层';
COMMENT ON COLUMN tenants.type  IS 'PERSONAL=注册即建（与用户1:1）/ TEAM=团队租户';
COMMENT ON COLUMN tenants.status IS '1=正常 / 0=禁用（禁用后三端拒绝访问）';

CREATE TABLE workspaces (
    id          BIGSERIAL    PRIMARY KEY,
    tenant_id   BIGINT       NOT NULL REFERENCES tenants(id),
    name        VARCHAR(100) NOT NULL,
    type        VARCHAR(20)  NOT NULL DEFAULT 'PERSONAL', -- PERSONAL / TEAM
    created_by  BIGINT       NOT NULL REFERENCES users(id),
    created_at  TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at  TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    deleted_at  TIMESTAMP
);

COMMENT ON TABLE  workspaces      IS '工作空间：资源归属与协作层，业务查询与向量检索的隔离单元';
COMMENT ON COLUMN workspaces.type IS 'PERSONAL=个人空间（挂 PERSONAL Tenant）/ TEAM=团队空间（挂独立 TEAM Tenant）';

CREATE INDEX idx_workspaces_tenant ON workspaces(tenant_id);

CREATE TABLE workspace_members (
    id           BIGSERIAL  PRIMARY KEY,
    workspace_id BIGINT     NOT NULL REFERENCES workspaces(id) ON DELETE CASCADE,
    user_id      BIGINT     NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    role         VARCHAR(20) NOT NULL DEFAULT 'MEMBER', -- OWNER / MEMBER
    status       SMALLINT   NOT NULL DEFAULT 1,         -- 1 正常 / 0 已移除
    joined_at    TIMESTAMP  NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uq_workspace_members_ws_user UNIQUE (workspace_id, user_id)
);

COMMENT ON TABLE  workspace_members       IS 'Workspace 成员关系：权限实时校验的唯一依据';
COMMENT ON COLUMN workspace_members.role  IS 'OWNER=空间所有者 / MEMBER=普通成员';

CREATE INDEX idx_workspace_members_user ON workspace_members(user_id);

-- ---------- 2. users 默认 Workspace ----------
ALTER TABLE users ADD COLUMN default_workspace_id BIGINT REFERENCES workspaces(id);
COMMENT ON COLUMN users.default_workspace_id IS '注册时创建的 PERSONAL Workspace，登录后默认进入';

-- ---------- 3. 存量迁移：为每个存量用户建 PERSONAL Tenant + Workspace ----------
INSERT INTO tenants (name, type, owner_user_id)
SELECT '个人租户', 'PERSONAL', id FROM users;

INSERT INTO workspaces (tenant_id, name, type, created_by)
SELECT t.id, '个人空间', 'PERSONAL', t.owner_user_id FROM tenants t;

INSERT INTO workspace_members (workspace_id, user_id, role)
SELECT w.id, w.created_by, 'OWNER' FROM workspaces w;

UPDATE users u
SET default_workspace_id = w.id
FROM workspaces w
WHERE w.type = 'PERSONAL' AND w.created_by = u.id;

-- 迁移期映射：user_id -> (tenant_id, workspace_id)，脚本结束随事务销毁
CREATE TEMP TABLE _user_ws ON COMMIT DROP AS
SELECT u.id  AS user_id,
       w.id  AS workspace_id,
       w.tenant_id AS tenant_id
FROM users u
JOIN workspaces w ON w.created_by = u.id AND w.type = 'PERSONAL';

-- ---------- 4. 业务表增加 tenant_id / workspace_id 并回填 ----------
-- 通用套路：先加 NOT NULL DEFAULT 0 列避免全表重写校验，回填后 DROP DEFAULT。

-- 4.1 直接带 user_id 的表
ALTER TABLE projects ADD COLUMN tenant_id BIGINT NOT NULL DEFAULT 0, ADD COLUMN workspace_id BIGINT NOT NULL DEFAULT 0;
UPDATE projects p SET tenant_id = m.tenant_id, workspace_id = m.workspace_id FROM _user_ws m WHERE m.user_id = p.user_id;
ALTER TABLE projects ALTER COLUMN tenant_id DROP DEFAULT, ALTER COLUMN workspace_id DROP DEFAULT;

ALTER TABLE documents ADD COLUMN tenant_id BIGINT NOT NULL DEFAULT 0, ADD COLUMN workspace_id BIGINT NOT NULL DEFAULT 0;
UPDATE documents d SET tenant_id = m.tenant_id, workspace_id = m.workspace_id FROM _user_ws m WHERE m.user_id = d.user_id;
ALTER TABLE documents ALTER COLUMN tenant_id DROP DEFAULT, ALTER COLUMN workspace_id DROP DEFAULT;

ALTER TABLE document_chunks ADD COLUMN tenant_id BIGINT NOT NULL DEFAULT 0, ADD COLUMN workspace_id BIGINT NOT NULL DEFAULT 0;
UPDATE document_chunks c SET tenant_id = m.tenant_id, workspace_id = m.workspace_id FROM _user_ws m WHERE m.user_id = c.user_id;
ALTER TABLE document_chunks ALTER COLUMN tenant_id DROP DEFAULT, ALTER COLUMN workspace_id DROP DEFAULT;

ALTER TABLE conversations ADD COLUMN tenant_id BIGINT NOT NULL DEFAULT 0, ADD COLUMN workspace_id BIGINT NOT NULL DEFAULT 0;
UPDATE conversations c SET tenant_id = m.tenant_id, workspace_id = m.workspace_id FROM _user_ws m WHERE m.user_id = c.user_id;
ALTER TABLE conversations ALTER COLUMN tenant_id DROP DEFAULT, ALTER COLUMN workspace_id DROP DEFAULT;

ALTER TABLE knowledge_bases ADD COLUMN tenant_id BIGINT NOT NULL DEFAULT 0, ADD COLUMN workspace_id BIGINT NOT NULL DEFAULT 0;
UPDATE knowledge_bases kb SET tenant_id = m.tenant_id, workspace_id = m.workspace_id FROM _user_ws m WHERE m.user_id = kb.user_id;
ALTER TABLE knowledge_bases ALTER COLUMN tenant_id DROP DEFAULT, ALTER COLUMN workspace_id DROP DEFAULT;

ALTER TABLE knowledge_documents ADD COLUMN tenant_id BIGINT NOT NULL DEFAULT 0, ADD COLUMN workspace_id BIGINT NOT NULL DEFAULT 0;
UPDATE knowledge_documents kd SET tenant_id = m.tenant_id, workspace_id = m.workspace_id FROM _user_ws m WHERE m.user_id = kd.user_id;
ALTER TABLE knowledge_documents ALTER COLUMN tenant_id DROP DEFAULT, ALTER COLUMN workspace_id DROP DEFAULT;

ALTER TABLE knowledge_chunks ADD COLUMN tenant_id BIGINT NOT NULL DEFAULT 0, ADD COLUMN workspace_id BIGINT NOT NULL DEFAULT 0;
UPDATE knowledge_chunks kc SET tenant_id = m.tenant_id, workspace_id = m.workspace_id FROM _user_ws m WHERE m.user_id = kc.user_id;
ALTER TABLE knowledge_chunks ALTER COLUMN tenant_id DROP DEFAULT, ALTER COLUMN workspace_id DROP DEFAULT;

ALTER TABLE usage_logs ADD COLUMN tenant_id BIGINT NOT NULL DEFAULT 0, ADD COLUMN workspace_id BIGINT NOT NULL DEFAULT 0;
UPDATE usage_logs ul SET tenant_id = m.tenant_id, workspace_id = m.workspace_id FROM _user_ws m WHERE m.user_id = ul.user_id;
ALTER TABLE usage_logs ALTER COLUMN tenant_id DROP DEFAULT, ALTER COLUMN workspace_id DROP DEFAULT;

ALTER TABLE feedback ADD COLUMN tenant_id BIGINT NOT NULL DEFAULT 0, ADD COLUMN workspace_id BIGINT NOT NULL DEFAULT 0;
UPDATE feedback f SET tenant_id = m.tenant_id, workspace_id = m.workspace_id FROM _user_ws m WHERE m.user_id = f.user_id;
ALTER TABLE feedback ALTER COLUMN tenant_id DROP DEFAULT, ALTER COLUMN workspace_id DROP DEFAULT;

ALTER TABLE chat_logs ADD COLUMN tenant_id BIGINT NOT NULL DEFAULT 0, ADD COLUMN workspace_id BIGINT NOT NULL DEFAULT 0;
UPDATE chat_logs cl SET tenant_id = m.tenant_id, workspace_id = m.workspace_id FROM _user_ws m WHERE m.user_id = cl.user_id;
ALTER TABLE chat_logs ALTER COLUMN tenant_id DROP DEFAULT, ALTER COLUMN workspace_id DROP DEFAULT;

ALTER TABLE user_memory ADD COLUMN tenant_id BIGINT NOT NULL DEFAULT 0, ADD COLUMN workspace_id BIGINT NOT NULL DEFAULT 0;
UPDATE user_memory um SET tenant_id = m.tenant_id, workspace_id = m.workspace_id FROM _user_ws m WHERE m.user_id = um.user_id;
ALTER TABLE user_memory ALTER COLUMN tenant_id DROP DEFAULT, ALTER COLUMN workspace_id DROP DEFAULT;

-- 4.2 经父级推导的表
-- messages：经 conversations 推导
ALTER TABLE messages ADD COLUMN tenant_id BIGINT NOT NULL DEFAULT 0, ADD COLUMN workspace_id BIGINT NOT NULL DEFAULT 0;
UPDATE messages msg
SET tenant_id = c.tenant_id, workspace_id = c.workspace_id
FROM conversations c
WHERE c.id = msg.conversation_id;
ALTER TABLE messages ALTER COLUMN tenant_id DROP DEFAULT, ALTER COLUMN workspace_id DROP DEFAULT;

-- answer_sources：经 messages 推导
ALTER TABLE answer_sources ADD COLUMN tenant_id BIGINT NOT NULL DEFAULT 0, ADD COLUMN workspace_id BIGINT NOT NULL DEFAULT 0;
UPDATE answer_sources src
SET tenant_id = msg.tenant_id, workspace_id = msg.workspace_id
FROM messages msg
WHERE msg.id = src.message_id;
ALTER TABLE answer_sources ALTER COLUMN tenant_id DROP DEFAULT, ALTER COLUMN workspace_id DROP DEFAULT;

-- document_jobs：经 documents 推导
ALTER TABLE document_jobs ADD COLUMN tenant_id BIGINT NOT NULL DEFAULT 0, ADD COLUMN workspace_id BIGINT NOT NULL DEFAULT 0;
UPDATE document_jobs dj
SET tenant_id = d.tenant_id, workspace_id = d.workspace_id
FROM documents d
WHERE d.id = dj.document_id;
ALTER TABLE document_jobs ALTER COLUMN tenant_id DROP DEFAULT, ALTER COLUMN workspace_id DROP DEFAULT;

-- 4.3 document_chunks 冗余 project_id（需求文档 3.6 项目链 pre-filter 目标模型：
--     chunk 行携带 project_id，检索 SQL 直接在 chunk 表内完成过滤）
ALTER TABLE document_chunks ADD COLUMN project_id BIGINT;
UPDATE document_chunks c
SET project_id = d.project_id
FROM documents d
WHERE d.id = c.document_id;
-- 不强制 NOT NULL：存量无项目归属的文档允许为空，新写入由服务端填充

-- ---------- 5. 约束与索引 ----------
-- 双字段外键：tenant_id 由 Workspace 主数据推导，这里只对 Workspace 建外键（Tenant 可经 Workspace 反查）
ALTER TABLE projects          ADD CONSTRAINT fk_projects_ws          FOREIGN KEY (workspace_id) REFERENCES workspaces(id);
ALTER TABLE documents         ADD CONSTRAINT fk_documents_ws         FOREIGN KEY (workspace_id) REFERENCES workspaces(id);
ALTER TABLE document_chunks   ADD CONSTRAINT fk_document_chunks_ws   FOREIGN KEY (workspace_id) REFERENCES workspaces(id);
ALTER TABLE conversations     ADD CONSTRAINT fk_conversations_ws     FOREIGN KEY (workspace_id) REFERENCES workspaces(id);
ALTER TABLE messages          ADD CONSTRAINT fk_messages_ws          FOREIGN KEY (workspace_id) REFERENCES workspaces(id);
ALTER TABLE answer_sources    ADD CONSTRAINT fk_answer_sources_ws    FOREIGN KEY (workspace_id) REFERENCES workspaces(id);
ALTER TABLE knowledge_bases   ADD CONSTRAINT fk_knowledge_bases_ws   FOREIGN KEY (workspace_id) REFERENCES workspaces(id);
ALTER TABLE knowledge_documents ADD CONSTRAINT fk_knowledge_documents_ws FOREIGN KEY (workspace_id) REFERENCES workspaces(id);
ALTER TABLE knowledge_chunks  ADD CONSTRAINT fk_knowledge_chunks_ws  FOREIGN KEY (workspace_id) REFERENCES workspaces(id);
ALTER TABLE document_jobs     ADD CONSTRAINT fk_document_jobs_ws     FOREIGN KEY (workspace_id) REFERENCES workspaces(id);
ALTER TABLE usage_logs        ADD CONSTRAINT fk_usage_logs_ws        FOREIGN KEY (workspace_id) REFERENCES workspaces(id);
ALTER TABLE feedback          ADD CONSTRAINT fk_feedback_ws          FOREIGN KEY (workspace_id) REFERENCES workspaces(id);
ALTER TABLE chat_logs         ADD CONSTRAINT fk_chat_logs_ws         FOREIGN KEY (workspace_id) REFERENCES workspaces(id);
ALTER TABLE user_memory       ADD CONSTRAINT fk_user_memory_ws       FOREIGN KEY (workspace_id) REFERENCES workspaces(id);

-- 通用租户索引：所有业务查询的前缀过滤
CREATE INDEX idx_projects_tenant_ws            ON projects (tenant_id, workspace_id);
CREATE INDEX idx_documents_tenant_ws           ON documents (tenant_id, workspace_id);
CREATE INDEX idx_conversations_tenant_ws       ON conversations (tenant_id, workspace_id);
CREATE INDEX idx_messages_tenant_ws            ON messages (tenant_id, workspace_id);
CREATE INDEX idx_answer_sources_tenant_ws      ON answer_sources (tenant_id, workspace_id);
CREATE INDEX idx_knowledge_bases_tenant_ws     ON knowledge_bases (tenant_id, workspace_id);
CREATE INDEX idx_knowledge_documents_tenant_ws ON knowledge_documents (tenant_id, workspace_id);
CREATE INDEX idx_knowledge_chunks_tenant_ws    ON knowledge_chunks (tenant_id, workspace_id);
CREATE INDEX idx_document_jobs_tenant_ws       ON document_jobs (tenant_id, workspace_id);
CREATE INDEX idx_usage_logs_tenant_ws          ON usage_logs (tenant_id, workspace_id);
CREATE INDEX idx_feedback_tenant_ws            ON feedback (tenant_id, workspace_id);
CREATE INDEX idx_chat_logs_tenant_ws           ON chat_logs (tenant_id, workspace_id);
CREATE INDEX idx_user_memory_tenant_ws         ON user_memory (tenant_id, workspace_id);

-- 向量检索 pre-filter 复合索引（需求文档 3.6：SQL 内过滤，禁止先 Top-N 再内存过滤）
CREATE INDEX idx_chunks_tenant_ws_project ON document_chunks (tenant_id, workspace_id, project_id);
CREATE INDEX idx_knowledge_chunks_tenant_ws_kb ON knowledge_chunks (tenant_id, workspace_id, knowledge_base_id);
