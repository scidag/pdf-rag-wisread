package com.wisread.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.wisread.configcenter.JsonbTypeHandler;

import java.time.Instant;

/**
 * 租户级配置覆盖（tenant_config）的持久化实体。
 * 仅允许覆盖注册表声明支持 Tenant 层级的键；行不存在即回退平台层。
 * 唯一约束 (tenant_id, config_key)；JSONB 列统一以 String 映射。
 */
@TableName(value = "tenant_config", autoResultMap = true)
public class TenantConfig {

    @TableId(type = IdType.AUTO)
    private Long id; // 主键ID，自增

    private Long tenantId; // 租户ID（tenants.id）

    private String configKey; // 配置键

    @TableField(typeHandler = JsonbTypeHandler.class)
    private String configValue; // 租户覆盖值（JSONB）

    private Boolean enabled; // true 生效 / false 跳过该层回退平台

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

    public Boolean getEnabled() {
        return enabled;
    }

    public void setEnabled(Boolean enabled) {
        this.enabled = enabled;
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
