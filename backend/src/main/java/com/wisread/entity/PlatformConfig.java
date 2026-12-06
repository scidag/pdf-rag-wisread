package com.wisread.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.wisread.configcenter.JsonbTypeHandler;

import java.time.Instant;

/**
 * 平台级配置（platform_config）的持久化实体。
 * 平台层是租户覆盖的基准层：提供 default_value（租户未覆盖时回退）与 min/max 平台护栏。
 * config_value 为 NULL 表示当前平台生效值取 default_value。
 * JSONB 列统一以 String 映射（见 {@link JsonbTypeHandler}）。
 */
@TableName(value = "platform_config", autoResultMap = true)
public class PlatformConfig {

    @TableId(type = IdType.AUTO)
    private Long id; // 主键ID，自增

    private String configKey; // 配置键（如 a1_upload_file_max_bytes），唯一

    @TableField(typeHandler = JsonbTypeHandler.class)
    private String configValue; // 当前平台生效值（JSONB）；NULL = 用 default_value

    private String valueType; // 值类型：LONG / DOUBLE / BOOLEAN / STRING / JSON

    @TableField(typeHandler = JsonbTypeHandler.class)
    private String defaultValue; // 平台默认值（JSONB）

    @TableField(typeHandler = JsonbTypeHandler.class)
    private String minValue; // 平台护栏下限（JSONB）

    @TableField(typeHandler = JsonbTypeHandler.class)
    private String maxValue; // 平台护栏上限（JSONB）

    private Boolean enabled; // 启用状态：true 生效 / false 跳过该层回退内置兜底

    private Long version; // 递增版本号，pub/sub 失效广播携带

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

    public String getValueType() {
        return valueType;
    }

    public void setValueType(String valueType) {
        this.valueType = valueType;
    }

    public String getDefaultValue() {
        return defaultValue;
    }

    public void setDefaultValue(String defaultValue) {
        this.defaultValue = defaultValue;
    }

    public String getMinValue() {
        return minValue;
    }

    public void setMinValue(String minValue) {
        this.minValue = minValue;
    }

    public String getMaxValue() {
        return maxValue;
    }

    public void setMaxValue(String maxValue) {
        this.maxValue = maxValue;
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
