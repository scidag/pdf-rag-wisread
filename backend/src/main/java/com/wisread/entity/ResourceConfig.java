package com.wisread.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.wisread.configcenter.JsonbTypeHandler;

import java.time.Instant;

/**
 * 资源级配置覆盖（resource_config）的持久化实体。
 * KB / Project 统一存本表，resource_id 无外键、按 resource_type 区分指向
 * knowledge_bases.id 或 projects.id。唯一约束
 * (tenant_id, workspace_id, resource_type, resource_id, config_key)。
 */
@TableName(value = "resource_config", autoResultMap = true)
public class ResourceConfig {

    /** 资源类型：知识库。 */
    public static final String TYPE_KB = "KB";

    /** 资源类型：项目。 */
    public static final String TYPE_PROJECT = "PROJECT";

    @TableId(type = IdType.AUTO)
    private Long id; // 主键ID，自增

    private Long tenantId; // 租户ID（tenants.id）

    private Long workspaceId; // 工作空间ID（workspaces.id）

    private String resourceType; // KB / PROJECT

    private Long resourceId; // knowledge_bases.id 或 projects.id

    private String configKey; // 配置键

    @TableField(typeHandler = JsonbTypeHandler.class)
    private String configValue; // 资源覆盖值（JSONB）

    private Long version; // 递增版本号，每次覆盖 +1

    private Long updatedBy; // 最近操作人（users.id）

    @TableField(fill = FieldFill.INSERT)
    private Instant createdAt;

    @TableField(fill = FieldFill.INSERT_UPDATE)
    private Instant updatedAt;

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public Long getTenantId() {
        return tenantId;
    }

    public void setTenantId(Long tenantId) {
        this.tenantId = tenantId;
    }

    public Long getWorkspaceId() {
        return workspaceId;
    }

    public void setWorkspaceId(Long workspaceId) {
        this.workspaceId = workspaceId;
    }

    public String getResourceType() {
        return resourceType;
    }

    public void setResourceType(String resourceType) {
        this.resourceType = resourceType;
    }

    public Long getResourceId() {
        return resourceId;
    }

    public void setResourceId(Long resourceId) {
        this.resourceId = resourceId;
    }

    public String getConfigKey() {
        return configKey;
    }

    public void setConfigKey(String configKey) {
        this.configKey = configKey;
    }

    public String getConfigValue() {
        return configValue;
    }

    public void setConfigValue(String configValue) {
        this.configValue = configValue;
    }

    public Long getVersion() {
        return version;
    }

    public void setVersion(Long version) {
        this.version = version;
    }

    public Long getUpdatedBy() {
        return updatedBy;
    }

    public void setUpdatedBy(Long updatedBy) {
        this.updatedBy = updatedBy;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(Instant createdAt) {
        this.createdAt = createdAt;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }

    public void setUpdatedAt(Instant updatedAt) {
        this.updatedAt = updatedAt;
    }
}
