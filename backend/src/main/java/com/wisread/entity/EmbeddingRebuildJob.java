package com.wisread.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;

import java.time.Instant;

/**
 * Embedding 影子重建任务（embedding_rebuild_jobs）的持久化实体（SaaS 阶段二 A13，需求文档 5.14）。
 *
 * <p>状态机：PENDING（已创建）→ RUNNING（影子向量生成中）→ SWITCHING（原子切换已提交）
 * → COMPLETED；任一步失败 → FAILED（影子数据保留，可发起续传）；用户主动取消 → CANCELLED。
 *
 * <p>注意：本表在租户拦截器白名单内（异步链路无上下文也可访问），
 * 隔离由服务层显式按 tenant_id 过滤。
 */
@TableName("embedding_rebuild_jobs")
public class EmbeddingRebuildJob {

    // 状态机取值：已创建待执行
    public static final String STATUS_PENDING = "PENDING";
    // 状态机取值：影子向量生成中
    public static final String STATUS_RUNNING = "RUNNING";
    // 状态机取值：原子切换已提交（单事务内完成版本切换）
    public static final String STATUS_SWITCHING = "SWITCHING";
    // 状态机取值：重建与切换全部完成
    public static final String STATUS_COMPLETED = "COMPLETED";
    // 状态机取值：失败（影子数据保留供续传）
    public static final String STATUS_FAILED = "FAILED";
    // 状态机取值：用户主动取消（影子数据清除）
    public static final String STATUS_CANCELLED = "CANCELLED";

    /** 活跃状态集合：同一租户同时只允许一个活跃任务。 */
    public static final java.util.Set<String> ACTIVE_STATUSES =
            java.util.Set.of(STATUS_PENDING, STATUS_RUNNING, STATUS_SWITCHING);

    @TableId(type = IdType.AUTO)
    private Long id; // 主键ID，自增

    private Long tenantId; // 归属租户ID（tenants.id）

    private Long triggeredBy; // 发起人 userId（Workspace OWNER）

    private String oldModel; // 切换前生效模型名

    private String targetModel; // 目标模型名（须在 model_registry 白名单内且同维度）

    private Integer targetDimensions; // 目标向量维度（本期必须与现列一致）

    private String status = STATUS_PENDING; // 状态机：PENDING/RUNNING/SWITCHING/COMPLETED/FAILED/CANCELLED

    private Long scopeProjectChunks; // 项目链（document_chunks）待重建分块数

    private Long scopeKbChunks; // 知识库链（knowledge_chunks）待重建分块数

    private Long rebuiltProjectChunks; // 项目链已重建分块数

    private Long rebuiltKbChunks; // 知识库链已重建分块数

    private String errorMessage; // 失败原因（成功时为 null）

    private Instant startedAt; // 开始执行时刻

    private Instant switchAt; // 原子切换完成时刻

    private Instant completedAt; // 最终完成/失败时刻

    @TableField(fill = FieldFill.INSERT)
    private Instant createdAt; // 创建时间

    @TableField(fill = FieldFill.INSERT_UPDATE)
    private Instant updatedAt; // 更新时间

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

    public Long getTriggeredBy() {
        return triggeredBy;
    }

    public void setTriggeredBy(Long triggeredBy) {
        this.triggeredBy = triggeredBy;
    }

    public String getOldModel() {
        return oldModel;
    }

    public void setOldModel(String oldModel) {
        this.oldModel = oldModel;
    }

    public String getTargetModel() {
        return targetModel;
    }

    public void setTargetModel(String targetModel) {
        this.targetModel = targetModel;
    }

    public Integer getTargetDimensions() {
        return targetDimensions;
    }

    public void setTargetDimensions(Integer targetDimensions) {
        this.targetDimensions = targetDimensions;
    }

    public String getStatus() {
        return status;
    }

    public void setStatus(String status) {
        this.status = status;
    }

    public Long getScopeProjectChunks() {
        return scopeProjectChunks;
    }

    public void setScopeProjectChunks(Long scopeProjectChunks) {
        this.scopeProjectChunks = scopeProjectChunks;
    }

    public Long getScopeKbChunks() {
        return scopeKbChunks;
    }

    public void setScopeKbChunks(Long scopeKbChunks) {
        this.scopeKbChunks = scopeKbChunks;
    }

    public Long getRebuiltProjectChunks() {
        return rebuiltProjectChunks;
    }

    public void setRebuiltProjectChunks(Long rebuiltProjectChunks) {
        this.rebuiltProjectChunks = rebuiltProjectChunks;
    }

    public Long getRebuiltKbChunks() {
        return rebuiltKbChunks;
    }

    public void setRebuiltKbChunks(Long rebuiltKbChunks) {
        this.rebuiltKbChunks = rebuiltKbChunks;
    }

    public String getErrorMessage() {
        return errorMessage;
    }

    public void setErrorMessage(String errorMessage) {
        this.errorMessage = errorMessage;
    }

    public Instant getStartedAt() {
        return startedAt;
    }

    public void setStartedAt(Instant startedAt) {
        this.startedAt = startedAt;
    }

    public Instant getSwitchAt() {
        return switchAt;
    }

    public void setSwitchAt(Instant switchAt) {
        this.switchAt = switchAt;
    }

    public Instant getCompletedAt() {
        return completedAt;
    }

    public void setCompletedAt(Instant completedAt) {
        this.completedAt = completedAt;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }
}
