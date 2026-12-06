package com.wisread.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.wisread.configcenter.JsonbTypeHandler;

import java.time.Instant;

/**
 * 配置变更审计日志（config_change_logs）的持久化实体。
 * 三层级（PLATFORM / TENANT / RESOURCE）统一记录；敏感值（Prompt 类）由服务层
 * 脱敏为 "***" 后写入，不得明文入库。仅插入，无更新。
 */
@TableName(value = "config_change_logs", autoResultMap = true)
public class ConfigChangeLog {

    @TableId(type = IdType.AUTO)
    private Long id; // 主键ID，自增

    private String configLevel; // PLATFORM / TENANT / RESOURCE

    private Long tenantId; // 租户ID（平台级为 NULL）

    private Long workspaceId; // 工作空间ID（非资源级为 NULL）

    private String resourceType; // KB / PROJECT（非资源级为 NULL）

    private Long resourceId; // 资源ID（非资源级为 NULL）

    private String configKey; // 配置键

    @TableField(typeHandler = JsonbTypeHandler.class)
    private String oldValue; // 变更前值（JSONB，敏感值已脱敏）

    @TableField(typeHandler = JsonbTypeHandler.class)
    private String newValue; // 变更后值（JSONB，敏感值已脱敏）

    private Long operatorId; // 操作人（users.id）

    private String changeReason; // 变更原因（可空）

    private Instant changedAt; // 变更时间（DB 默认当前时间）

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public String getConfigLevel() {
        return configLevel;
    }

    public void setConfigLevel(String configLevel) {
        this.configLevel = configLevel;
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

    public String getOldValue() {
        return oldValue;
    }

    public void setOldValue(String oldValue) {
        this.oldValue = oldValue;
    }

    public String getNewValue() {
        return newValue;
    }

    public void setNewValue(String newValue) {
        this.newValue = newValue;
    }

    public Long getOperatorId() {
        return operatorId;
    }

    public void setOperatorId(Long operatorId) {
        this.operatorId = operatorId;
    }

    public String getChangeReason() {
        return changeReason;
    }

    public void setChangeReason(String changeReason) {
        this.changeReason = changeReason;
    }

    public Instant getChangedAt() {
        return changedAt;
    }

    public void setChangedAt(Instant changedAt) {
        this.changedAt = changedAt;
    }
}
