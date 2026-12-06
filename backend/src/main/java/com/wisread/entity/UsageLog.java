package com.wisread.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;

import java.math.BigDecimal;
import java.time.Instant;

/**
 * 用量记录表（usage_logs）的持久化实体。
 * 系统每次调用大模型（如生成回答、向量化）都会记录 token 消耗，
 * 用于用户维度的用量统计、成本核算与配额控制。
 */
@TableName("usage_logs")
public class UsageLog {

    @TableId(type = IdType.AUTO)
    private Long id; // 主键ID，自增

    private Long userId; // 产生该用量的用户ID（users.id）

    private Long tenantId; // 租户ID（SaaS 阶段一）

    private Long workspaceId; // 工作空间ID（SaaS 阶段一）

    private String model; // 调用的模型名称，如 gpt-xxx 或某嵌入模型

    private Integer inputTokens; // 本次调用输入的 token 数量（提示词侧）

    private Integer outputTokens; // 本次调用输出的 token 数量（生成侧）

    private BigDecimal costEstimate; // 本次调用估算成本（按 model_registry 每 1K token 单价计算，未登记模型为 NULL）

    private String tokenType; // 计量类型（SaaS 阶段二）：LLM / EMBEDDING；存量行为 NULL，不参与月度配额统计

    private Long knowledgeBaseId; // 知识库链归属（knowledge_bases.id，可空）

    private Long projectId; // 项目链归属（projects.id，可空）

    private String requestId; // 链路关联 ID（traceId），便于对账与排障

    @TableField(fill = FieldFill.INSERT)
    private Instant createdAt; // 记录创建时间，插入时自动填充

    public Long getId() {
        return id;
    }

    public Long getUserId() {
        return userId;
    }

    public void setUserId(Long userId) {
        this.userId = userId;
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

    public String getModel() {
        return model;
    }

    public void setModel(String model) {
        this.model = model;
    }

    public Integer getInputTokens() {
        return inputTokens;
    }

    public void setInputTokens(Integer inputTokens) {
        this.inputTokens = inputTokens;
    }

    public Integer getOutputTokens() {
        return outputTokens;
    }

    public void setOutputTokens(Integer outputTokens) {
        this.outputTokens = outputTokens;
    }

    public BigDecimal getCostEstimate() {
        return costEstimate;
    }

    public void setCostEstimate(BigDecimal costEstimate) {
        this.costEstimate = costEstimate;
    }

    public String getTokenType() {
        return tokenType;
    }

    public void setTokenType(String tokenType) {
        this.tokenType = tokenType;
    }

    public Long getKnowledgeBaseId() {
        return knowledgeBaseId;
    }

    public void setKnowledgeBaseId(Long knowledgeBaseId) {
        this.knowledgeBaseId = knowledgeBaseId;
    }

    public Long getProjectId() {
        return projectId;
    }

    public void setProjectId(Long projectId) {
        this.projectId = projectId;
    }

    public String getRequestId() {
        return requestId;
    }

    public void setRequestId(String requestId) {
        this.requestId = requestId;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }
}
