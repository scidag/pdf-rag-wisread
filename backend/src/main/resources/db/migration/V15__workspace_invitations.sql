-- =====================================================================
-- V15：Workspace 成员邀请表（SaaS 阶段三，需求文档 7.3）
--   共享库由 PC 端 Flyway 统一管理；租户端经 JdbcTemplate 访问本表，
--   不直接建表。邀请规则：
--   - 绑定邮箱、有效期 7 天、一次性使用
--   - 数据库仅保存 SHA-256 token_hash，明文 token 只在生成时展示一次
--   - 过期（EXPIRED，读取时按 expires_at 推导）、已使用（USED）、
--     已撤销（REVOKED）状态明确区分
-- =====================================================================

CREATE TABLE workspace_invitations (
    id            BIGSERIAL    PRIMARY KEY,
    workspace_id  BIGINT       NOT NULL REFERENCES workspaces(id) ON DELETE CASCADE,
    tenant_id     BIGINT       NOT NULL REFERENCES tenants(id),
    email         VARCHAR(255) NOT NULL,
    role          VARCHAR(20)  NOT NULL DEFAULT 'MEMBER',   -- OWNER / MEMBER
    token_hash    CHAR(64)     NOT NULL,                    -- SHA-256 hex（小写）
    status        VARCHAR(20)  NOT NULL DEFAULT 'PENDING',  -- PENDING / USED / REVOKED
    invited_by    BIGINT       NOT NULL REFERENCES users(id),
    expires_at    TIMESTAMP    NOT NULL,
    used_at       TIMESTAMP,
    used_by       BIGINT,
    created_at    TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at    TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uq_workspace_invitations_hash UNIQUE (token_hash)
);

COMMENT ON TABLE  workspace_invitations        IS 'Workspace 成员邀请：绑定邮箱、7 天有效、一次性；DB 仅存 SHA-256 token_hash';
COMMENT ON COLUMN workspace_invitations.status IS 'PENDING=待接受 / USED=已使用 / REVOKED=已撤销 / EXPIRED=过期（读取时按 expires_at 推导，不落库）';
COMMENT ON COLUMN workspace_invitations.role   IS '接受邀请后授予的 Workspace 角色，本期仅 MEMBER';

-- 同一 Workspace 同一邮箱只允许一条待接受邀请（撤销/过期后可重新邀请）
CREATE UNIQUE INDEX uq_workspace_invitations_pending
    ON workspace_invitations (workspace_id, email) WHERE status = 'PENDING';

CREATE INDEX idx_workspace_invitations_ws    ON workspace_invitations (workspace_id, status);
CREATE INDEX idx_workspace_invitations_email ON workspace_invitations (email);
