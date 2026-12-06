package com.wisread.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;

import java.math.BigDecimal;
import java.time.Instant;

/**
 * 模型注册表（model_registry）的持久化实体（SaaS 阶段二，需求文档 10.7 / A12 / A13）。
 * 平台维护模型白名单与单价：enabled = 平台白名单开关（租户只能选 enabled 的模型）；
 * price_input / price_output 为每 1K token 单价（成本核算用）；
 * dimensions 为 EMBEDDING 专用向量维度，须与目标列 VECTOR(n) 一致。
 * 注意：本表在租户拦截器白名单内（平台级数据），服务层只读。
 */
@TableName("model_registry")
public class ModelRegistry {

    // 模型类型取值：对话模型
    public static final String TYPE_CHAT = "CHAT";
    // 模型类型取值：向量化模型
    public static final String TYPE_EMBEDDING = "EMBEDDING";

    @TableId(type = IdType.AUTO)
    private Long id; // 主键ID，自增

    private String modelType; // 模型类型：CHAT / EMBEDDING

    private String provider; // 供应方：dashscope / openai 兼容等

    private String modelName; // 模型名称

    private Integer dimensions; // EMBEDDING 专用：向量维度

    private BigDecimal priceInput; // 每 1K token 输入单价（可空）

    private BigDecimal priceOutput; // 每 1K token 输出单价（EMBEDDING 为 NULL，可空）

    private Integer maxContext; // 上下文窗口（可空）

    private Boolean enabled; // 平台白名单开关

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

    public String getModelType() {
        return modelType;
    }

    public void setModelType(String modelType) {
        this.modelType = modelType;
    }

    public String getProvider() {
        return provider;
    }

    public void setProvider(String provider) {
        this.provider = provider;
    }

    public String getModelName() {
        return modelName;
    }

    public void setModelName(String modelName) {
        this.modelName = modelName;
    }

    public Integer getDimensions() {
        return dimensions;
    }

    public void setDimensions(Integer dimensions) {
        this.dimensions = dimensions;
    }

    public BigDecimal getPriceInput() {
        return priceInput;
    }

    public void setPriceInput(BigDecimal priceInput) {
        this.priceInput = priceInput;
    }

    public BigDecimal getPriceOutput() {
        return priceOutput;
    }

    public void setPriceOutput(BigDecimal priceOutput) {
        this.priceOutput = priceOutput;
    }

    public Integer getMaxContext() {
        return maxContext;
    }

    public void setMaxContext(Integer maxContext) {
        this.maxContext = maxContext;
    }

    public Boolean getEnabled() {
        return enabled;
    }

    public void setEnabled(Boolean enabled) {
        this.enabled = enabled;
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
