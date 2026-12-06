package com.wisread.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;

import java.time.Instant;

/**
 * Workspace 成员关系（workspace_members）的持久化实体。
 * 成员资格是权限实时校验的唯一依据（需求文档 3.4）：
 * JWT/请求头中的 workspaceId 仅表示"意图"，是否有效一律以本表为准。
 */
@TableName("workspace_members")
public class WorkspaceMember {

    public static final String ROLE_OWNER = "OWNER";
    public static final String ROLE_MEMBER = "MEMBER";

    @TableId(type = IdType.AUTO)
    private Long id; // 主键ID，自增

    private Long workspaceId; // 工作空间（workspaces.id）

    private Long userId; // 成员用户（users.id）

    private String role; // 空间内角色：OWNER / MEMBER

    private Short status = 1; // 状态：1 正常 / 0 已移除

    private Instant joinedAt; // 加入时间（DB 默认当前时间）

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public Long getWorkspaceId() {
        return workspaceId;
    }

    public void setWorkspaceId(Long workspaceId) {
        this.workspaceId = workspaceId;
    }

    public Long getUserId() {
        return userId;
    }

    public void setUserId(Long userId) {
        this.userId = userId;
    }

    public String getRole() {
        return role;
    }

    public void setRole(String role) {
        this.role = role;
    }

    public Short getStatus() {
        return status;
    }

    public void setStatus(Short status) {
        this.status = status;
    }

    public Instant getJoinedAt() {
        return joinedAt;
    }

    public void setJoinedAt(Instant joinedAt) {
        this.joinedAt = joinedAt;
    }
}
